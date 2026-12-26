package me.cortex.voxy.client;

import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.world.service.IngestAdmission;
import me.cortex.voxy.common.world.service.SectionRetryQueue;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.ColumnRetryQueue;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.event.level.LevelEvent;

/** Client-thread ownership of deferred edits, scoped to one instance and one exact level. */
@EventBusSubscriber(modid = VoxyCommon.MOD_ID, value = Dist.CLIENT)
public final class ClientSectionIngest {
    private static final int SECTIONS_PER_TICK = 16;
    private static final int COLUMNS_PER_TICK = 8;
    private final VoxyClientInstance instance;
    private final SectionRetryQueue pending = new SectionRetryQueue();
    private final ColumnRetryQueue<ClientLevel, LevelChunk> columns = new ColumnRetryQueue<>(
            (level, x, z) -> ((ICheekyClientChunkCache) level.getChunkSource()).voxy$cheekyGetChunk(x, z),
            this::captureColumn);
    private ClientLevel source;

    ClientSectionIngest(VoxyClientInstance instance) {
        this.instance = instance;
    }

    int pendingCount() { return pending.size(); }
    int pendingColumns() { return columns.size(); }

    private void track(ClientLevel level) {
        source = pending.size() == 0 && columns.size() == 0 ? null : level;
    }

    void clear() {
        pending.clear();
        columns.clear();
        source = null;
    }

    /** Only the current world's own FULL cache slots have reliable retry and eviction hooks. */
    private static boolean replayable(ClientLevel level, LevelChunk chunk, int x, int z) {
        var mc = Minecraft.getInstance();
        return mc.isSameThread() && mc.level == level && chunk.getLevel() == level
                && ((ICheekyClientChunkCache) level.getChunkSource()).voxy$cheekyGetChunk(x, z) == chunk;
    }

    /** Preserve the existing immediate snapshot when a source has no reliable unload path. */
    public static void submitColumn(ClientLevel level, int x, int z) {
        var cache = level.getChunkSource();
        if (cache == null) return;
        var chunk = cache.getChunk(x, z, ChunkStatus.FULL, false);
        if (chunk == null) return;
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance client)
                || !replayable(level, chunk, x, z)) {
            VoxelIngestService.tryAutoIngestChunk(chunk);
            return;
        }
        var id = WorldIdentifier.of(level);
        if (id == null || !client.isIngestEnabled(id)) return;
        var edits = client.sectionIngest;
        if (edits.source != null && edits.source != level) edits.flush();
        edits.columns.submit(level, x, z, chunk);
        edits.track(level);
    }

    /** Keep ordinary edits out of the section queue, but invalidate an existing partial read. */
    public static void invalidateColumn(ClientLevel level, int x, int z) {
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance client)
                || !Minecraft.getInstance().isSameThread()) return;
        var edits = client.sectionIngest;
        if (edits.source != level || edits.columns.size() == 0) return;
        var stored = ((ICheekyClientChunkCache) level.getChunkSource()).voxy$cheekyGetChunk(x, z);
        if (stored != null) edits.columns.restart(level, x, z, stored);
    }

    /** Sodium removal and Bobby drop may be the last complete snapshot. */
    public static void submitFinalColumn(LevelChunk chunk) {
        if (!VoxelIngestService.tryAutoIngestChunk(chunk) || !Minecraft.getInstance().isSameThread()
                || !(VoxyCommon.getInstance() instanceof VoxyClientInstance client)) return;
        var edits = client.sectionIngest;
        if (edits.source == null || edits.source != chunk.getLevel()) return;
        var pos = chunk.getPos();
        edits.columns.discard(edits.source, pos.x, pos.z, chunk);
        edits.covered(chunk, 0, chunk.getSectionsCount());
        edits.track(edits.source);
    }

    private int captureColumn(LevelChunk chunk, int first, boolean replayable) {
        try {
            var level = chunk.getLevel();
            var id = WorldIdentifier.of(level);
            if (id == null || !instance.isIngestEnabled(id)) return -1;
            var engine = instance.getOrCreate(id);
            if (engine == null) return -1;
            var pos = chunk.getPos();
            // A center change can leave the old slot readable outside the FULL lookup range.
            boolean current = replayable && level.getChunkSource().getChunk(pos.x, pos.z, ChunkStatus.FULL, false) == chunk;
            var result = instance.getIngestService().enqueueColumn(engine, chunk, first, current);
            // An unlit nonempty column may have submitted nothing. Keep independent edits
            // until the corresponding range actually passed admission.
            int end = result.litAndQueued() ? chunk.getSectionsCount() : result.retryFrom();
            if (end > first) covered(chunk, first, end);
            return result.retryFrom();
        } catch (Exception failure) {
            Logger.error("Could not read client column " + chunk.getPos(), failure);
            return -1;
        }
    }

    private void covered(LevelChunk chunk, int first, int end) {
        var pos = chunk.getPos();
        pending.flushColumn(pos.x, pos.z, chunk.getMinSection() + first, chunk.getMinSection() + end, ignored -> {});
    }

    public static void submit(ClientLevel level, SectionPos pos) {
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance client)) return;
        var id = WorldIdentifier.of(level);
        if (id == null || !client.isIngestEnabled(id)
                || pos.y() < level.getMinSection() || pos.y() >= level.getMaxSection()) return;
        var cache = level.getChunkSource();
        var chunk = cache.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false);
        if (chunk == null) return;
        var edits = client.sectionIngest;
        var mc = Minecraft.getInstance();
        if (!replayable(level, chunk, pos.x(), pos.z())) {
            // Auxiliary worlds and chunks supplied outside the vanilla slots have no
            // guaranteed tick/unload path. Keep the original event's world and light source.
            if (mc.isSameThread() && edits.source == level) {
                edits.pending.discard(pos.asLong());
                edits.track(level);
            }
            edits.capture(level, chunk, pos, false);
            return;
        }
        if (edits.source != null && edits.source != level) edits.flush();
        boolean inColumn = edits.columns.restart(level, pos.x(), pos.z(), chunk);
        edits.pending.submit(pos.asLong(), key -> inColumn || edits.capture(level, chunk, pos, true));
        edits.track(level);
    }

    /** True only for a transient capacity refusal. Read palettes and both lights on this thread. */
    private boolean capture(ClientLevel level, LevelChunk chunk, SectionPos pos, boolean replayable) {
        if (chunk == null || pos.y() < chunk.getMinSection() || pos.y() >= chunk.getMaxSection()) return false;
        try {
            var id = WorldIdentifier.of(level);
            if (id == null || !instance.isIngestEnabled(id)) return false;
            var engine = instance.getOrCreate(id);
            if (engine == null) return false;
            var section = chunk.getSection(chunk.getSectionIndexFromSectionY(pos.y()));
            var light = level.getLightEngine();
            var block = light.getLayerListener(LightLayer.BLOCK).getDataLayerData(pos);
            var sky = light.getLayerListener(LightLayer.SKY).getDataLayerData(pos);
            if (!replayable) {
                VoxelIngestService.rawIngest(engine, chunk, section, pos.x(), pos.y(), pos.z(), block, sky);
                return false;
            }
            return VoxelIngestService.ingestLoadedSection(engine, chunk, section,
                    pos.x(), pos.y(), pos.z(), block, sky) == IngestAdmission.RETRY;
        } catch (Exception failure) {
            Logger.error("Could not read client section " + pos, failure);
            return false;
        }
    }

    @SubscribeEvent
    public static void tick(ClientTickEvent.Post event) {
        if (VoxyCommon.getInstance() instanceof VoxyClientInstance client) client.sectionIngest.retry();
    }

    private void retry() {
        if (source == null) return;
        if (source != Minecraft.getInstance().level || !instance.isIngestEnabled(WorldIdentifier.of(source))) {
            flush();
            return;
        }
        if (instance.getIngestService().isBackpressured()) return;
        var level = source;
        var cache = level.getChunkSource();
        columns.tick(COLUMNS_PER_TICK);
        if (instance.getIngestService().isBackpressured()) {
            track(level);
            return;
        }
        pending.tick(SECTIONS_PER_TICK, key -> {
            var pos = SectionPos.of(key);
            var stored = ((ICheekyClientChunkCache) cache).voxy$cheekyGetChunk(pos.x(), pos.z());
            if (stored == null) return false;
            var chunk = cache.getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false);
            // The view center may have moved while the old slot is still populated.
            return capture(level, stored, pos, stored == chunk);
        });
        track(level);
    }

    /** Called even on storage slot replacement, before ClientLevel clears entities and lighting. */
    public static void unloading(LevelChunk chunk) {
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance client)) return;
        var edits = client.sectionIngest;
        var level = edits.source;
        if (level == null || level != chunk.getLevel()) return;
        var pos = chunk.getPos();
        edits.columns.unload(level, pos.x, pos.z, chunk);
        edits.pending.flushColumn(pos.x, pos.z, chunk.getMinSection(), chunk.getMaxSection(),
                key -> edits.capture(level, chunk, SectionPos.of(key), false));
        edits.track(level);
    }

    /** A view-radius change copies retained chunks without calling ClientLevel.unload on evictions. */
    public static void resized(ClientChunkCache cache, ICheekyClientChunkCache previous) {
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance client)) return;
        var edits = client.sectionIngest;
        if (edits.source == null || edits.source.getChunkSource() != cache) return;
        edits.flushEvictions(previous, (ICheekyClientChunkCache) cache);
    }

    @SubscribeEvent
    public static void levelUnloading(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ClientLevel level
                && VoxyCommon.getInstance() instanceof VoxyClientInstance client
                && client.sectionIngest.source == level) client.sectionIngest.flush();
    }

    void flush() {
        if (source == null) return;
        if (instance.isIngestEnabled(WorldIdentifier.of(source))) {
            flushEvictions((ICheekyClientChunkCache) source.getChunkSource(), null);
        } else {
            clear();
        }
    }

    private void flushEvictions(ICheekyClientChunkCache previous, ICheekyClientChunkCache retained) {
        var level = source;
        if (retained == null) columns.flushLevel(level);
        else columns.flushEvicted(level, (l, x, z) -> previous.voxy$cheekyGetChunk(x, z),
                (l, x, z) -> retained.voxy$cheekyGetChunk(x, z));
        pending.flushIf(key -> retained == null || retained.voxy$cheekyGetChunk(SectionPos.x(key), SectionPos.z(key))
                        != previous.voxy$cheekyGetChunk(SectionPos.x(key), SectionPos.z(key)),
                key -> capture(level, previous.voxy$cheekyGetChunk(SectionPos.x(key), SectionPos.z(key)), SectionPos.of(key), false));
        track(level);
    }
}
