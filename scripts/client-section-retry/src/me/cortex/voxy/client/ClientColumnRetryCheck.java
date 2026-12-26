package me.cortex.voxy.client;

import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.mixin.sodium.AccessorSodiumWorldRenderer;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import me.cortex.voxy.commonImpl.network.VoxyNetwork;
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.neoforged.neoforge.event.level.LevelEvent;

import java.nio.file.Files;
import java.nio.file.Path;

/** Runs after the section probe, on the client thread, in the same disposable world. */
final class ClientColumnRetryCheck {
    private static final int PREFIX = 3;

    static void run(ClientLevel level, VoxyClientInstance client, ChunkPos center) throws Exception {
        var service = client.getIngestService();
        var edits = client.sectionIngest;
        var field = VoxelIngestService.class.getDeclaredField("ingestQueue");
        field.setAccessible(true);
        var queue = field.get(service);
        var id = WorldIdentifier.of(level);
        var engine = client.getOrCreate(id);
        var cache = level.getChunkSource();
        var manager = ((AccessorSodiumWorldRenderer) SodiumWorldRenderer.instanceNullable()).getRenderSectionManager();
        var kept = cache.getChunk(center.x, center.z, ChunkStatus.FULL, false);
        var moved = cache.getChunk(center.x, center.z - 1, ChunkStatus.FULL, false);
        var evicted = cache.getChunk(center.x + 1, center.z, ChunkStatus.FULL, false);
        check(kept != null && moved != null && evicted != null, "missing client columns");
        int size = kept.getSectionsCount();
        var low = SectionPos.of(center, kept.getMinSection() + 1);
        var high = SectionPos.of(center, kept.getMaxSection() - 1);
        synchronized (queue) {
            fill(level, engine, service, PREFIX);
            set(kept, low, Blocks.EMERALD_BLOCK);
            var before = service.getStats();
            manager.onChunkAdded(center.x, center.z);
            var full = service.getStats();
            check(edits.pendingColumns() == 1 && full.queued() == full.taskTarget()
                    && full.refused() == before.refused() + 1 && full.overTarget() == before.overTarget(),
                    "expected a partial column " + full);
            for (int i = 0; i < 50; i++) {
                level.setBlocksDirty(low.origin(), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState());
            }
            set(kept, low, Blocks.GOLD_BLOCK);
            set(kept, high, Blocks.DIAMOND_BLOCK);
            ClientSectionIngest.tick(null);
            check(full.equals(service.getStats()) && edits.pendingColumns() == 1, "capture while full");
            System.out.println("CLIENT_COLUMN_RETRY_PRESSURE prefix=" + PREFIX + " " + full);
        }
        drain(service);
        verify(engine, low, Blocks.EMERALD_BLOCK);
        synchronized (queue) {
            var before = service.getStats();
            ClientSectionIngest.tick(null);
            check(service.getTaskCount() == size && edits.pendingColumns() == 0 && edits.pendingCount() == 0
                    && service.getStats().coalesced() == before.coalesced(), "edited prefix or duplicate section");
        }
        drain(service);
        verify(engine, low, Blocks.GOLD_BLOCK);
        check((verify(engine, high, Blocks.DIAMOND_BLOCK) & 15) == 15, "implicit skylight lost");
        synchronized (queue) {
            fill(level, engine, service, PREFIX);
            manager.onChunkAdded(center.x, center.z);
            check(edits.pendingColumns() == 1 && service.isBackpressured(), "expected a second partial column");
            set(kept, high, Blocks.LAPIS_BLOCK);
        }
        drain(service);
        synchronized (queue) {
            ClientSectionIngest.tick(null);
            check(service.getTaskCount() == size - PREFIX && edits.pendingColumns() == 0, "repeated prefix");
        }
        drain(service);
        verify(engine, high, Blocks.LAPIS_BLOCK);
        System.out.println("CLIENT_COLUMN_RETRY_RESUME PASS edited=" + size + " suffix=" + (size - PREFIX));

        synchronized (queue) {
            fill(level, engine, service, PREFIX);
            manager.onChunkAdded(center.x, center.z);
            check(edits.pendingColumns() == 1, "missing prefix before ordinary placement");
            // Ordinary placements do not normally request a section snapshot.
            level.setServerVerifiedBlockState(low.origin(), Blocks.IRON_BLOCK.defaultBlockState(), 2);
            check(edits.pendingCount() == 0, "placement created a new section request");
        }
        drain(service);
        verify(engine, low, Blocks.GOLD_BLOCK);
        synchronized (queue) {
            ClientSectionIngest.tick(null);
            check(service.getTaskCount() == size && edits.pendingColumns() == 0, "placement left a stale prefix");
        }
        drain(service);
        verify(engine, low, Blocks.IRON_BLOCK);
        System.out.println("CLIENT_COLUMN_RETRY_PLACEMENT PASS sodium=true prefixUpdated=true");

        var slot = SectionPos.of(moved.getPos(), high.y());
        var edge = SectionPos.of(evicted.getPos(), high.y());
        synchronized (queue) {
            fill(level, engine, service, 0);
            manager.onChunkAdded(center.x, center.z);
            try {
                VoxyConfig.CONFIG.ingestEnabled = false;
                ClientSectionIngest.tick(null);
                check(edits.pendingColumns() == 0, "disabled column leaked");
            } finally { VoxyConfig.CONFIG.ingestEnabled = true; }
            manager.onChunkAdded(center.x, center.z);
            ClientSectionIngest.submit(level, edge);
            check(edits.pendingColumns() == 1 && edits.pendingCount() == 1, "missing pre-authority keys");
            var handler = VoxyNetwork.class.getDeclaredField("clientHandler");
            handler.setAccessible(true);
            ((VoxyNetwork.ClientHandler) handler.get(null)).handleHello(new VoxyNetwork.HelloS2C(VoxyNetwork.PROTOCOL_VERSION));
            check(VoxyClientNetwork.isServerAuthoritative() && edits.pendingColumns() == 0
                    && edits.pendingCount() == 0, "authority takeover left local work");
            VoxyClientNetwork.onLoggingOut(null);
            var before = service.getStats();
            ClientSectionIngest.submit(level, slot);
            manager.onChunkAdded(slot.x(), slot.z());
            manager.onChunkAdded(edge.x(), edge.z());
            manager.onChunkAdded(center.x, center.z);
            check(edits.pendingColumns() == 3, "missing deferred columns");
            set(moved, slot, Blocks.GOLD_BLOCK);
            set(evicted, edge, Blocks.DIAMOND_BLOCK);
            set(kept, high, Blocks.EMERALD_BLOCK);
            // Radius 2 means an 11-wide ring. Replace the exact outgoing slot via vanilla packet handling.
            cache.updateViewRadius(2);
            var data = new ClientboundLevelChunkPacketData(moved);
            int x = slot.x() + 11;
            cache.updateViewCenter(x, slot.z());
            var buf = data.getReadBuffer();
            try {
                check(cache.replaceWithPacketData(x, slot.z(), buf, data.getHeightmaps(),
                        data.getBlockEntitiesTagsConsumer(x, slot.z())) != null, "replacement failed");
            } finally { buf.release(); }
            check(edits.pendingColumns() == 2 && edits.pendingCount() == 0
                    && service.getStats().coalesced() == before.coalesced(), "slot replacement or overlap");
            cache.updateViewCenter(center.x, center.z);
            cache.updateViewRadius(6);
            cache.updateViewCenter(center.x - 5, center.z);
            cache.updateViewRadius(2);
            cache.updateViewCenter(center.x, center.z);
            check(edits.pendingColumns() == 1, "resize must keep the center column");
            ClientSectionIngest.levelUnloading(new LevelEvent.Unload(level));
            check(edits.pendingColumns() == 0 && service.getTaskCount() == before.queued() + 3 * size,
                    "level exit left pending work");
            System.out.println("CLIENT_COLUMN_RETRY_EVICT PASS authority=true resize=true slot=true " + service.getStats());
        }
        drain(service);
        verify(engine, slot, Blocks.GOLD_BLOCK);
        verify(engine, edge, Blocks.DIAMOND_BLOCK);
        verify(engine, high, Blocks.EMERALD_BLOCK);
        synchronized (queue) {
            fill(level, engine, service, PREFIX);
            manager.onChunkAdded(center.x, center.z);
            check(edits.pendingColumns() == 1, "missing cursor before Sodium removal");
            set(kept, low, Blocks.LAPIS_BLOCK);
            manager.onChunkRemoved(center.x, center.z);
            check(edits.pendingColumns() == 0 && service.getTaskCount() == service.getStats().taskTarget() + size - PREFIX,
                    "Sodium removal did not replace the prefix and retire the suffix");
        }
        drain(service);
        verify(engine, low, Blocks.LAPIS_BLOCK);
        System.out.println("CLIENT_COLUMN_RETRY_REMOVE PASS finalSnapshot=true");
        synchronized (queue) {
            fill(level, engine, service, PREFIX);
            manager.onChunkAdded(center.x, center.z);
            check(edits.pendingColumns() == 1, "missing cursor before session shutdown");
            set(kept, high, Blocks.GOLD_BLOCK);
        }
        ClientSessionEvents.sessionEnd();
        check(VoxyCommon.getInstance() == null && !engine.isLive() && edits.pendingColumns() == 0
                && edits.pendingCount() == 0, "client did not shut down");
        drain(service);
        var reopened = new WorldEngine(client.createStorage(id));
        try { verify(reopened, high, Blocks.GOLD_BLOCK); }
        finally { reopened.free(); }
        String result = "CLIENT_COLUMN_RETRY_PASS persisted=1 pending=0 " + service.getStats();
        Files.writeString(Path.of("client-column-retry.pass"), result);
        System.out.println(result);
    }

    private static void fill(ClientLevel level, WorldEngine engine, VoxelIngestService service, int room) {
        check(service.getTaskCount() == 0, "expected an empty queue");
        var air = new LevelChunkSection(level.registryAccess().registryOrThrow(Registries.BIOME));
        int count = service.getStats().taskTarget() - room;
        for (int i = 0; i < count; i++) {
            check(VoxelIngestService.rawIngest(engine, null, air, 20000 + ((i >> 4) & 31),
                    (i & 15) - 4, 20000 + (i >> 9), null, null), "filler refused");
        }
    }

    private static void drain(VoxelIngestService service) {
        check(service.blockTillEmpty(30000), "queue drain timeout");
        var stats = service.getStats();
        check(stats.keys() == 0 && stats.arrayBytes() == 0 && stats.compatibilityBytes() == 0, "queue leak " + stats);
    }

    private static void set(LevelChunk chunk, SectionPos pos, Block block) {
        chunk.getSection(chunk.getSectionIndexFromSectionY(pos.y())).setBlockState(0, 0, 0, block.defaultBlockState());
    }

    private static int verify(WorldEngine engine, SectionPos pos, Block expected) {
        var section = engine.acquire(0, pos.x() >> 1, pos.y() >> 1, pos.z() >> 1);
        try {
            long voxel = section.get(WorldSection.getIndex((pos.x() & 1) * 16, (pos.y() & 1) * 16, (pos.z() & 1) * 16));
            var state = engine.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(voxel));
            check(state.is(expected), "expected " + expected + " at " + pos + " got " + state);
            return Mapper.getLightId(voxel);
        } finally { section.release(); }
    }

    private static void check(boolean passed, String message) {
        if (!passed) throw new AssertionError(message);
    }
}
