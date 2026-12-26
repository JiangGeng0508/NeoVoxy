package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.thread.ServiceManager;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static me.cortex.voxy.testing.Reflect.get;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class VoxelIngestServiceTest {
    static final class Fixture implements AutoCloseable {
        final ServiceManager pool = new ServiceManager(n -> {});
        final WorldEngine world;
        final VoxelIngestService service;
        boolean stopped;
        Fixture() { this(section -> {}, IngestTaskQueue.HEAP_TARGET, IngestTaskQueue.TASK_TARGET); }
        Fixture(Consumer<LevelChunkSection> beforeConvert, long bytes, int tasks) {
            this(new SectionSerializationStorage(new MemoryStorageBackend()), false, beforeConvert, bytes, tasks);
        }
        Fixture(SectionStorage storage, boolean reuse, Consumer<LevelChunkSection> beforeConvert, long bytes, int tasks) {
            world = new WorldEngine(storage, null, reuse);
            world.setSaveCallback((w, section, nonBlocking, acquired) -> {
                storage.saveSection(section); section.setNotDirty(); return false;
            });
            service = new VoxelIngestService(pool, beforeConvert, bytes, tasks);
        }
        boolean offer(int x, LevelChunkSection source, DataLayer light, VoxelIngestService.IngestBatch batch) {
            return service.rawIngest0(world, null, source, x, 0, 0, light, null, batch);
        }
        int refs() throws Exception { return ((AtomicInteger) get(world, "refCount")).get(); }
        BlockState read(int x) {
            var section = world.acquire(0, x >> 1, 0, 0);
            try { return world.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(section.get((x & 1) * 16))); }
            finally { section.release(); }
        }
        public void close() {
            if (!stopped) service.shutdown();
            pool.shutdown(); world.free();
        }
    }

    static VoxelIngestService.IngestBatch batch(List<Boolean> results) {
        var batch = VoxelIngestService.createBatch(b -> results.add(b.succeeded())); batch.await(1); return batch;
    }
    static LevelChunkSection stone() { return IngestSnapshotTest.section(Blocks.STONE.defaultBlockState()); }
    static DataLayer light() { var light = new DataLayer(); light.set(0, 0, 0, 7); return light; }

    @Test void queuedPayloadDoesNotRetainLevelChunkDirectly() {
        assertTrue(Arrays.stream(VoxelIngestService.IngestSection.class.getRecordComponents())
                .noneMatch(component -> component.getType().getName().equals("net.minecraft.world.level.chunk.LevelChunk")));
    }

    @Test void repeatedUpdatesKeepLatestSnapshotReleaseOldRefsAndWriteFinalVoxels() throws Exception {
        try (var f = new Fixture()) {
            var source = stone();
            for (int i = 0; i < 100; i++) {
                source.setBlockState(0, 0, 0, i == 99 ? Blocks.GOLD_BLOCK.defaultBlockState() : Blocks.DIRT.defaultBlockState());
                assertTrue(f.offer(0, source, light(), null));
            }
            source.setBlockState(0, 0, 0, Blocks.AIR.defaultBlockState());
            assertEquals(1, f.refs()); assertEquals(1, f.service.getTaskCount());
            assertEquals(99, f.service.getStats().coalesced());
            assertEquals(4096, f.service.getStats().arrayBytes());
            assertEquals(0, f.pool.tryRunAJob()); assertEquals(1, f.pool.tryRunAJob());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(0));
            assertEquals(0, f.refs()); assertEquals(0, f.service.getStats().arrayBytes());
            assertTrue(f.service.blockTillEmpty(0));
        }
    }

    @Test void supersededAndSuccessfulBatchesAreEachCompletedExactlyOnce() throws Exception {
        try (var f = new Fixture()) {
            var results = new ArrayList<Boolean>(); var first = batch(results); var latest = batch(results);
            assertTrue(f.offer(0, stone(), null, first));
            assertTrue(f.offer(0, IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState()), null, latest));
            assertEquals(List.of(false), results); assertEquals(1, f.refs());
            assertEquals(0, f.pool.tryRunAJob());
            assertEquals(List.of(false, true), results); assertEquals(0, f.refs());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(0));
        }
    }

    @Test void rejectedReplayableTaskLeavesBatchResponsibilityWithCallerAndCanRetryAfterDrain() throws Exception {
        try (var f = new Fixture(section -> {}, 2048, 10)) {
            assertTrue(f.offer(0, stone(), light(), null));
            var results = new ArrayList<Boolean>(); var rejected = batch(results);
            assertFalse(f.offer(2, stone(), light(), rejected));
            assertTrue(results.isEmpty()); assertEquals(1, f.refs());
            assertEquals(1, f.service.getStats().refused());
            assertTrue(f.service.isBackpressured());
            rejected.taskDone(false); assertEquals(List.of(false), results);
            assertEquals(0, f.pool.tryRunAJob());
            assertFalse(f.service.isBackpressured());
            assertTrue(f.offer(2, stone(), light(), batch(results)));
            assertEquals(0, f.pool.tryRunAJob());
            assertEquals(List.of(false, true), results); assertEquals(0, f.refs());
            assertSame(Blocks.STONE.defaultBlockState(), f.read(2));
        }
    }

    @Test void ordinaryUpdatesOverTargetAreNeverSilentlyRejected() throws Exception {
        try (var f = new Fixture(section -> {}, 1, 1)) {
            assertTrue(f.offer(0, stone(), light(), null));
            assertTrue(f.offer(2, IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState()), light(), null));
            assertEquals(2, f.service.getTaskCount()); assertEquals(2, f.refs());
            assertEquals(2, f.service.getStats().overTarget()); assertTrue(f.service.getStats().pressure() > 1);
            assertEquals(0, f.pool.tryRunAJob()); assertEquals(0, f.pool.tryRunAJob());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(2)); assertEquals(0, f.refs());
        }
    }

    @Test void sameSectionCannotWriteConcurrentlyButOtherSectionsCanProgress() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var first = new AtomicInteger();
        try (var f = new Fixture(section -> {
            if (first.getAndIncrement() == 0) {
                entered.countDown();
                try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
                catch (InterruptedException e) { throw new RuntimeException(e); }
            }
        }, 1 << 20, 100); var threads = Executors.newSingleThreadExecutor()) {
            assertTrue(f.offer(0, stone(), light(), null));
            var running = threads.submit(f.pool::tryRunAJob);
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                assertTrue(f.offer(0, IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState()), light(), null));
                assertEquals(1, f.service.getStats().running()); assertEquals(1, f.service.getStats().queued());
                assertEquals(4096, f.service.getStats().arrayBytes());
                assertFalse(f.service.blockTillEmpty(10));
                assertNotEquals(0, f.pool.tryRunAJob(), "pending version must not run before older writer finishes");
                assertTrue(f.offer(2, stone(), light(), null)); assertEquals(0, f.pool.tryRunAJob());
                assertSame(Blocks.STONE.defaultBlockState(), f.read(2));
            } finally { release.countDown(); }
            assertEquals(0, running.get(5, TimeUnit.SECONDS));
            assertEquals(0, f.pool.tryRunAJob());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(0)); assertEquals(0, f.refs());
        }
    }

    @Test void shutdownCancelsPendingBatchAndRejectsLateOffersWithoutRefLeaks() throws Exception {
        try (var f = new Fixture()) {
            var results = new ArrayList<Boolean>();
            assertTrue(f.offer(0, stone(), light(), batch(results))); assertEquals(1, f.refs());
            f.service.shutdown(); f.stopped = true;
            assertEquals(List.of(false), results); assertEquals(0, f.refs());
            assertEquals(0, f.service.getStats().arrayBytes());
            var late = batch(results); assertFalse(f.offer(0, stone(), light(), late));
            assertEquals(List.of(false), results); late.taskDone(false);
            assertEquals(List.of(false, false), results); assertEquals(0, f.refs());
        }
    }

    @Test void conversionFailureReportsBatchFailureAndReturnsBytesAndReference() throws Exception {
        try (var f = new Fixture(section -> { throw new IllegalStateException("injected conversion failure"); }, 8192, 10)) {
            var results = new ArrayList<Boolean>();
            assertTrue(f.offer(0, stone(), light(), batch(results)));
            assertEquals(0, f.pool.tryRunAJob());
            assertEquals(List.of(false), results); assertEquals(0, f.refs());
            assertEquals(0, f.service.getTaskCount()); assertEquals(0, f.service.getStats().arrayBytes());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, WorldEngine.MAX_LOD_LAYER})
    void parentReadFailureReleasesChildAndRetryRepairsAncestry(int failedLevel) throws Exception {
        var storage = new SectionSerializationStorage(new MemoryStorageBackend()) {
            boolean fail = true;
            @Override public int loadSection(WorldSection section) {
                if (fail && section.lvl == failedLevel) {
                    fail = false;
                    throw new IllegalStateException("injected parent read failure");
                }
                return super.loadSection(section);
            }
        };
        try (var f = new Fixture(storage, false, s -> {}, IngestTaskQueue.HEAP_TARGET, IngestTaskQueue.TASK_TARGET)) {
            verifyUpdateRecovery(f, failedLevel - 1);
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2, WorldEngine.MAX_LOD_LAYER})
    void dirtyCallbackFailureStillSavesChildAndRetryRepairsAncestry(int failedLevel) throws Exception {
        try (var f = new Fixture()) {
            f.world.setDirtyCallback((section, flags, neighbors) -> {
                if (section.lvl == failedLevel) throw new IllegalStateException("injected dirty callback failure");
            });
            verifyUpdateRecovery(f, failedLevel);
        }
    }

    private static void verifyUpdateRecovery(Fixture f, int lastWrittenLevel) throws Exception {
        var saver = new SectionSavingService(f.pool);
        f.world.setSaveCallback(saver::enqueueSave);
        try {
            var results = new ArrayList<Boolean>();
            var available = new ArrayList<Long>();
            f.world.addDataListener(available::add);
            ingestAndDrain(f, saver, results);
            assertEquals(List.of(false), results);
            assertTrue(available.contains(WorldEngine.getWorldSectionId(lastWrittenLevel, 0, 0, 0)));
            assertSavedStone(f, lastWrittenLevel);

            f.world.setDirtyCallback(null);
            ingestAndDrain(f, saver, results);
            assertEquals(List.of(false, true), results);
            assertSavedStone(f, WorldEngine.MAX_LOD_LAYER);
        } finally { saver.shutdown(); }
    }

    private static void ingestAndDrain(Fixture f, SectionSavingService saver, List<Boolean> results) throws Exception {
        assertTrue(f.offer(0, stone(), light(), batch(results)));
        assertEquals(0, f.pool.tryRunAJob());
        for (int i = 0; i <= WorldEngine.MAX_LOD_LAYER && saver.getTaskCount() != 0; i++) {
            assertEquals(0, f.pool.tryRunAJob());
        }
        assertEquals(0, f.refs());
        assertEquals(0, f.service.getTaskCount());
        assertEquals(0, f.service.getStats().arrayBytes());
        assertEquals(0, saver.getTaskCount());
        assertEquals(0, f.world.getActiveSectionCount());
        assertFalse(f.world.isWorldUsed());
    }

    private static void assertSavedStone(Fixture f, int lastLevel) {
        // Read storage directly. A warm tracker entry could hide a missing save.
        for (int level = 0; level <= lastLevel; level++) {
            var saved = WorldSection._createRawUntrackedUnsafeSection(level, 0, 0, 0);
            assertEquals(0, f.world.storage.loadSection(saved), "missing level " + level);
            int blockId = Mapper.getBlockId(saved.get(0));
            assertSame(Blocks.STONE.defaultBlockState(), f.world.getMapper().getBlockStateFromBlockId(blockId));
            assertEquals(level == 0 ? 255 : 1, Byte.toUnsignedInt(saved.getNonEmptyChildren()), "level " + level);
            if (level == 0) assertEquals(4096, saved.getNonEmptyBlockCount());
        }
    }

    @Test void retryClearsEmptyBranchWithoutReleasingAnotherReaderOrRemovingSibling() {
        try (var f = new Fixture()) {
            // These two branches first meet at level 4.
            for (int x : new int[]{0, 16}) {
                assertTrue(f.offer(x, stone(), null, null));
                assertEquals(0, f.pool.tryRunAJob());
            }
            var reader = f.world.acquire(0, 0, 0, 0);
            try {
                var results = new ArrayList<Boolean>();
                var air = IngestSnapshotTest.section(Blocks.AIR.defaultBlockState());
                f.world.setDirtyCallback((section, flags, neighbors) -> {
                    if (section.lvl == 0) throw new IllegalStateException("injected clear failure");
                });
                assertTrue(f.offer(0, air, null, batch(results)));
                assertEquals(0, f.pool.tryRunAJob());
                assertEquals(List.of(false), results);
                assertEquals(1, reader.getRefCount());
                f.world.setDirtyCallback(null);
                assertTrue(f.offer(0, air, null, batch(results)));
                assertEquals(0, f.pool.tryRunAJob());
                assertEquals(List.of(false, true), results);
                assertEquals(1, reader.getRefCount());
            } finally { reader.release(); }
            assertFalse(f.world.isWorldUsed());
            for (int level = 0; level <= WorldEngine.MAX_LOD_LAYER; level++) {
                var saved = WorldSection._createRawUntrackedUnsafeSection(level, 0, 0, 0);
                assertEquals(0, f.world.storage.loadSection(saved));
                assertTrue(Mapper.isAir(saved.get(0)));
                assertEquals(level == WorldEngine.MAX_LOD_LAYER ? 2 : 0, saved.getNonEmptyChildren());
            }
        }
    }

    @Test void captureFailureReturnsBothCaptureAndTaskReferencesWithoutTakingBatchOwnership() throws Exception {
        try (var f = new Fixture()) {
            var results = new ArrayList<Boolean>(); var rejected = batch(results);
            assertFalse(f.offer(0, null, null, rejected));
            assertEquals(0, f.refs()); assertEquals(0, f.service.getTaskCount());
            assertTrue(results.isEmpty()); rejected.taskDone(false);
            assertEquals(List.of(false), results);
        }
    }

    @Test void shutdownWaitsForRunningConversionAndCancelsItsPendingSuccessor() throws Exception {
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        var results = new java.util.concurrent.CopyOnWriteArrayList<Boolean>();
        try (var f = new Fixture(section -> {
            entered.countDown();
            try { assertTrue(release.await(10, TimeUnit.SECONDS)); }
            catch (InterruptedException e) { throw new RuntimeException(e); }
        }, 8192, 10); var threads = Executors.newFixedThreadPool(2)) {
            assertTrue(f.offer(0, stone(), light(), batch(results)));
            var worker = threads.submit(f.pool::tryRunAJob);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            assertTrue(f.offer(0, stone(), light(), batch(results)));
            var closing = threads.submit(f.service::shutdown);
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (results.isEmpty() && System.nanoTime() < deadline) Thread.yield();
                assertEquals(List.of(false), results);
                assertFalse(closing.isDone()); assertEquals(1, f.refs());
                assertEquals(1, f.service.getTaskCount()); assertFalse(f.service.blockTillEmpty(10));
            } finally { release.countDown(); }
            assertEquals(0, worker.get(5, TimeUnit.SECONDS)); closing.get(5, TimeUnit.SECONDS); f.stopped = true;
            assertEquals(List.of(false, true), results); assertEquals(0, f.refs());
            assertTrue(f.service.blockTillEmpty(0)); assertEquals(0, f.service.getStats().arrayBytes());
        }
    }

    @Test void chunklessLatestPayloadInheritsUnpersistedMaterialsButExplicitEmptyOrRemovedHolderWins() {
        var key = new IngestTaskQueue.Key(new Object(), 0, 0, 0);
        var holders = new long[64]; holders[0] = 1;
        var material = new me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat.Material(Blocks.STONE.defaultBlockState(), -1);
        var tiles = new me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat.SectionSnapshot(0, 0, 0,
                List.of(material), List.of(new me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat.Cell(0, 0, 15)), holders);
        var oldData = new VoxelIngestService.IngestSection(0, 0, 0, null, null, null,
                new net.minecraft.world.level.block.entity.BlockEntity[1], stone(), null, null, tiles, null, 6);
        var old = new IngestTaskQueue.Task<>(key, oldData, 0, IngestSnapshot.compatibilityEstimate(1, tiles));
        var latestSection = IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState());
        var results = new ArrayList<Boolean>(); var latestBatch = batch(results);
        var latestData = new VoxelIngestService.IngestSection(0, 0, 0, null, null, null,
                new net.minecraft.world.level.block.entity.BlockEntity[0], latestSection, light(), null, null, latestBatch, 6);
        var latest = new IngestTaskQueue.Task<>(key, latestData, 2048, 0);
        var merged = VoxelIngestService.mergePending(old, latest);
        assertSame(tiles, merged.value().littleTiles()); assertSame(oldData.domumBlockEntities(), merged.value().domumBlockEntities());
        assertSame(latestSection, merged.value().section()); assertSame(latestBatch, merged.value().batch());
        assertEquals(2048, merged.arrayBytes()); assertEquals(old.compatibilityBytes(), merged.compatibilityBytes());

        var empty = new me.cortex.voxy.commonImpl.compat.littletiles.LittleTilesCompat.SectionSnapshot(0, 0, 0, List.of(), List.of(), new long[64]);
        var emptyData = new VoxelIngestService.IngestSection(0, 0, 0, null, null, null,
                new net.minecraft.world.level.block.entity.BlockEntity[0], latestSection, null, null, empty, null, 4);
        assertSame(empty, VoxelIngestService.mergePending(old, new IngestTaskQueue.Task<>(key, emptyData, 0, 512)).value().littleTiles());
        var removedData = new VoxelIngestService.IngestSection(0, 0, 0, null, null, null,
                new net.minecraft.world.level.block.entity.BlockEntity[0], stone(), null, null, null, null, 0);
        var removed = VoxelIngestService.mergePending(old, new IngestTaskQueue.Task<>(key, removedData, 0, 0));
        assertNull(removed.value().littleTiles()); assertEquals(0, removed.value().domumBlockEntities().length);
        assertEquals(0, removed.compatibilityBytes());
    }
}
