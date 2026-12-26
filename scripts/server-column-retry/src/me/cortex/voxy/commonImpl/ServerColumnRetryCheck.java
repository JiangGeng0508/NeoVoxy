package me.cortex.voxy.commonImpl;

import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.EventHooks;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.server.ServerStoppedEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

/** The Gradle init script starts a private server with ingestion disabled during world setup. */
@EventBusSubscriber(modid = "voxy", value = Dist.DEDICATED_SERVER)
public final class ServerColumnRetryCheck {
    private static final int PREFIX = 3;
    private static VoxyServerInstance instance;
    private static WorldIdentifier overworldId;
    private static WorldEngine overworld, nether;
    private static BlockPos outgoing, chest, stopping;
    private static int ticks, queuedBeforeUnload, pendingBeforeUnload;
    private static boolean unloaded, stoppingWithWork;

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void tick(ServerTickEvent.Post event) throws Exception {
        var server = event.getServer();
        if (++ticks > 1200) throw new AssertionError("Timed out waiting for a real server unload");
        if (stoppingWithWork) return;
        if (instance == null) {
            instance = (VoxyServerInstance) VoxyCommon.getInstance();
            var level = server.overworld();
            var other = server.getLevel(Level.NETHER);
            var a = level.getChunk(-20, 20);
            var b = other.getChunk(-20, 20);
            var leaving = level.getChunk(20, 20);
            chest = leaving.getPos().getBlockAt(8, 100, 8);
            leaving.setBlockState(chest, Blocks.CHEST.defaultBlockState(), false);
            check(leaving.getBlockEntities().containsKey(chest), "missing fixture chest");
            overworldId = WorldIdentifier.of(level);
            overworld = instance.getEngineForLevel(level);
            nether = instance.getEngineForLevel(other);
            check(overworld != nether, "dimensions share an engine");
            enabled(true);
            try {
                unlit(level);
                exercise(level, other, a, b);
                pauseWithPrefix(level);
                outgoing = marker(leaving, leaving.getSectionsCount() - 2);
                EventHooks.fireChunkWatch(FakePlayerFactory.getMinecraft(level), leaving, level);
                check(instance.pendingColumns() == 1, "watch event did not queue the outgoing column");
                instance.tickColumns();
                check(instance.getIngestService().isBackpressured() && instance.pendingColumns() == 1,
                        "outgoing column did not stall after prefix");
                set(leaving, outgoing, Blocks.GOLD_BLOCK);
                // Let the normal UNKNOWN ticket expire while all consumers remain paused.
            } catch (Throwable failure) {
                instance.updateDedicatedThreads();
                throw failure;
            }
            return;
        }
        if (!unloaded) return;
        var service = instance.getIngestService();
        if (service.getTaskCount() != 0 || instance.pendingColumns() != 0) return;
        verify(overworld, outgoing, Blocks.GOLD_BLOCK);
        drained();
        // Queue a last edit after the normal Post handler. No more ticks will run.
        enabled(false);
        var level = server.overworld();
        var last = level.getChunk(-18, -19);
        enabled(true);
        stopping = marker(last, last.getSectionsCount() - 2);
        set(last, stopping, Blocks.DIAMOND_BLOCK);
        level.updateNeighborsAt(stopping, Blocks.DIAMOND_BLOCK);
        check(instance.pendingColumns() == 1, "missing final edit before stop");
        stoppingWithWork = true;
        server.halt(false);
    }

    private static void unlit(ServerLevel level) throws Exception {
        var chunk = new LevelChunk(level, new ChunkPos(30000, 30000));
        var service = instance.getIngestService();
        var pos = marker(chunk, 0);
        instance.getThreadPool().setNumThreads(0);
        set(chunk, pos, Blocks.STONE);
        check(!service.enqueueIngest(overworld, chunk) && service.getTaskCount() == 0, "unlit solid admitted");
        check(service.enqueueColumn(overworld, chunk, 0, true).retryFrom() < 0, "unlit solid deferred");
        set(chunk, pos, Blocks.AIR);
        check(!service.enqueueIngest(overworld, chunk) && service.getTaskCount() == chunk.getSectionsCount(),
                "unlit air must enqueue a clear but report false");
        resumeAndDrain();
        System.out.println("SERVER_COLUMN_RETRY_UNLIT PASS sections=" + chunk.getSectionsCount());
    }

    private static void exercise(ServerLevel level, ServerLevel other, LevelChunk a, LevelChunk b) throws Exception {
        var service = instance.getIngestService();
        var low = marker(a, 1);
        var high = marker(a, a.getSectionsCount() - 1);
        var alternate = marker(b, 1);
        level.updateNeighborsAt(low, Blocks.STONE);
        enabled(false);
        instance.tickColumns();
        check(instance.pendingColumns() == 0, "disabled keys retained");
        enabled(true);
        pauseWithPrefix(level);
        var before = service.getStats();
        for (int i = 0; i < 50; i++) {
            set(a, low, i == 49 ? Blocks.EMERALD_BLOCK : Blocks.STONE);
            level.updateNeighborsAt(low, Blocks.STONE);
        }
        other.updateNeighborsAt(alternate, Blocks.STONE);
        check(instance.pendingColumns() == 2 && service.getTaskCount() == before.queued(),
                "dimension collision, duplicate keys or eager capture");
        instance.tickColumns();
        var full = service.getStats();
        check(full.queued() == full.taskTarget() && full.overTarget() == before.overTarget()
                && full.refused() == before.refused() + 1 && instance.pendingColumns() == 2,
                "wrong partial admission " + full);
        set(a, low, Blocks.GOLD_BLOCK);
        level.updateNeighborsAt(low, Blocks.GOLD_BLOCK);
        // Both changes below need a fresh read, with no further event.
        set(a, high, Blocks.GOLD_BLOCK);
        set(b, alternate, Blocks.DIAMOND_BLOCK);
        instance.tickColumns();
        check(full.equals(service.getStats()), "full tick kept capturing");
        System.out.println("SERVER_COLUMN_RETRY_PRESSURE pending=2 prefix=" + PREFIX + " " + full);
        resumeAndDrain();
        verify(overworld, low, Blocks.EMERALD_BLOCK);
        instance.getThreadPool().setNumThreads(0);
        instance.tickColumns();
        check(instance.pendingColumns() == 0 && service.getTaskCount() == a.getSectionsCount() + b.getSectionsCount(),
                "edit did not invalidate an accepted prefix");
        resumeAndDrain();
        verify(overworld, low, Blocks.GOLD_BLOCK);
        int light = verify(overworld, high, Blocks.GOLD_BLOCK);
        var sky = level.getLightEngine().getLayerListener(LightLayer.SKY);
        check(sky.getDataLayerData(SectionPos.of(high)) == null && (light & 15) == 15, "implicit sky " + light);
        verify(nether, alternate, Blocks.DIAMOND_BLOCK);
        System.out.println("SERVER_COLUMN_RETRY_REREAD PASS dimensions=2 implicitSky=" + (light & 15));

        // Without a new event, only the unaccepted suffix needs to be read again.
        pauseWithPrefix(level);
        EventHooks.fireChunkWatch(FakePlayerFactory.getMinecraft(level), a, level);
        instance.tickColumns();
        check(instance.pendingColumns() == 1 && service.isBackpressured(), "expected partial watch");
        set(a, high, Blocks.LAPIS_BLOCK);
        resumeAndDrain();
        instance.getThreadPool().setNumThreads(0);
        instance.tickColumns();
        int suffix = a.getSectionsCount() - PREFIX;
        check(instance.pendingColumns() == 0 && service.getTaskCount() == suffix, "prefix unnecessarily replayed");
        resumeAndDrain();
        verify(overworld, high, Blocks.LAPIS_BLOCK);
        System.out.println("SERVER_COLUMN_RETRY_RESUME PASS suffix=" + suffix);
    }

    private static void pauseWithPrefix(ServerLevel level) {
        instance.getThreadPool().setNumThreads(0);
        var air = new LevelChunkSection(level.registryAccess().registryOrThrow(Registries.BIOME));
        var stats = instance.getIngestService().getStats();
        check(stats.queued() + stats.running() == 0, "backlog before pressure");
        for (int i = 0; i < stats.taskTarget() - PREFIX; i++) {
            check(VoxelIngestService.rawIngest(overworld, null, air,
                    20000 + ((i >> 4) & 31), (i & 15) - 4, 20000 + (i >> 9), null, null), "filler refused");
        }
    }

    @SubscribeEvent(priority = EventPriority.HIGHEST)
    public static void beforeUnload(ChunkEvent.Unload event) {
        if (!target(event)) return;
        var chunk = (LevelChunk) event.getChunk();
        var pos = chunk.getPos();
        var level = (ServerLevel) chunk.getLevel();
        check(level.getChunkSource().getChunkNow(pos.x, pos.z) == null, "expected invisible holder");
        check(chunk.getBlockEntities().containsKey(chest), "entities already gone");
        queuedBeforeUnload = instance.getIngestService().getTaskCount();
        pendingBeforeUnload = instance.pendingColumns();
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void afterUnload(ChunkEvent.Unload event) {
        if (!target(event)) return;
        try {
            int suffix = event.getChunk().getSectionsCount() - PREFIX;
            var stats = instance.getIngestService().getStats();
            check(stats.queued() == queuedBeforeUnload + suffix && stats.overTarget() >= suffix
                    && instance.pendingColumns() == pendingBeforeUnload - 1, "bad unload suffix " + stats);
            System.out.println("SERVER_COLUMN_RETRY_UNLOAD PASS invisible=true chest=true suffix=" + suffix + " " + stats);
            unloaded = true;
        } finally {
            instance.updateDedicatedThreads();
        }
    }

    private static boolean target(ChunkEvent.Unload event) {
        return outgoing != null && !unloaded && event.getLevel() instanceof ServerLevel level
                && level.dimension() == Level.OVERWORLD
                && event.getChunk().getPos().equals(new ChunkPos(outgoing));
    }

    @SubscribeEvent
    public static void stopped(ServerStoppedEvent event) throws Exception {
        check(stoppingWithWork && VoxyCommon.getInstance() == null && !instance.isRunning(), "unexpected stop");
        drained();
        check(instance.pendingColumns() == 0 && !overworld.isLive() && !nether.isLive(), "shutdown did not finish");
        var reopened = new WorldEngine(instance.createStorage(overworldId));
        try {
            verify(reopened, outgoing, Blocks.GOLD_BLOCK);
            verify(reopened, stopping, Blocks.DIAMOND_BLOCK);
        } finally {
            reopened.free();
        }
        String result = "SERVER_COLUMN_RETRY_PASS persisted=2 pending=0 " + instance.getIngestService().getStats();
        Files.writeString(Path.of("server-column-retry.pass"), result);
        System.out.println(result);
    }

    private static void enabled(boolean enabled) {
        System.setProperty("voxy.serverIngest", Boolean.toString(enabled));
    }

    private static void resumeAndDrain() throws Exception {
        instance.updateDedicatedThreads();
        check(instance.getIngestService().blockTillEmpty(30000), "ingest drain timed out");
        drained();
    }

    private static void drained() throws Exception {
        var stats = instance.getIngestService().getStats();
        check(stats.queued() + stats.running() == 0 && stats.keys() == 0
                && stats.arrayBytes() + stats.compatibilityBytes() == 0, "queue leak " + stats);
        var field = WorldEngine.class.getDeclaredField("refCount");
        field.setAccessible(true);
        for (var engine : new WorldEngine[]{overworld, nether}) {
            check(((AtomicInteger) field.get(engine)).get() == 0, "engine reference leak");
        }
    }

    private static BlockPos marker(LevelChunk chunk, int section) {
        return chunk.getPos().getBlockAt(4, chunk.getMinBuildHeight() + section * 16 + 4, 4);
    }

    private static void set(LevelChunk chunk, BlockPos pos, Block block) {
        chunk.getSection(chunk.getSectionIndex(pos.getY())).setBlockState(4, 4, 4, block.defaultBlockState());
    }

    private static int verify(WorldEngine engine, BlockPos pos, Block expected) {
        var section = engine.acquire(0, pos.getX() >> 5, pos.getY() >> 5, pos.getZ() >> 5);
        try {
            long voxel = section.get(WorldSection.getIndex(pos.getX() & 31, pos.getY() & 31, pos.getZ() & 31));
            var state = engine.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(voxel));
            check(state.is(expected), "expected " + expected + " at " + pos + " but got " + state);
            return Mapper.getLightId(voxel);
        } finally {
            section.release();
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
