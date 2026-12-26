package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.LongPredicate;

import static me.cortex.voxy.common.world.service.VoxelIngestServiceTest.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class SectionRetryQueueTest {
    @Test void stalledConsumerRetainsOnlyKeysThenRereadsLatestBlocksAndLight() throws Exception {
        try (var f = new Fixture(section -> {}, 8192, 1)) {
            var pending = new SectionRetryQueue();
            var sections = new HashMap<Long, LevelChunkSection>();
            var lights = new HashMap<Long, DataLayer>();
            var reads = new ArrayList<Long>();
            var completions = new ArrayList<Boolean>();
            LongPredicate needsRetry = key -> {
                reads.add(key);
                var batch = batch(completions);
                if (f.offer(SectionPos.x(key), sections.get(key), lights.get(key), batch)) return false;
                batch.taskDone(false);
                return true;
            };

            // No worker until we explicitly run one job. Another position occupies the only slot.
            assertTrue(f.offer(0, stone(), light(), null));
            long a = SectionPos.asLong(2, 0, 0), b = SectionPos.asLong(-2, 0, 0);
            for (long key : new long[]{a, b}) {
                sections.put(key, stone());
                lights.put(key, light());
                for (int i = 0; i < 100; i++) pending.submit(key, needsRetry);
            }
            assertEquals(2, pending.size());
            assertEquals(List.of(a), reads, "coalesce bursts before allocating any more snapshots");
            assertEquals(List.of(false), completions);
            assertEquals(1, f.refs());
            assertEquals(2048, f.service.getStats().arrayBytes());
            assertEquals(0, f.service.getStats().overTarget());

            // Both the chunk section object and the live light values can change without
            // another event. A queued snapshot or a closure over the first chunk would be stale.
            for (long key : new long[]{a, b}) {
                sections.put(key, IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState()));
                lights.get(key).set(0, 0, 0, 12);
            }
            for (long key : new long[]{a, b}) {
                assertEquals(0, f.pool.tryRunAJob());
                pending.tick(1, needsRetry);
                assertEquals(key, reads.getLast().longValue());
                assertEquals(1, f.refs());
                assertEquals(1, f.service.getTaskCount());
                sections.get(key).setBlockState(0, 0, 0, Blocks.DIRT.defaultBlockState());
                lights.get(key).set(0, 0, 0, 1);
            }
            assertEquals(0, f.pool.tryRunAJob());
            for (int x : new int[]{2, -2}) {
                assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(x));
                var saved = f.world.acquire(0, x >> 1, 0, 0);
                try { assertEquals(0xC0, Mapper.getLightId(saved.get(0))); }
                finally { saved.release(); }
            }
            assertEquals(List.of(false, true, true), completions);
            assertEquals(0, pending.size());
            assertEquals(0, f.refs());
            assertEquals(0, f.service.getStats().arrayBytes());
            assertEquals(0, f.service.getStats().compatibilityBytes());
        }
    }

    @Test void insufficientHeadroomBelowTargetStillRetriesEvenIfTheConsumerHasAlreadyDrained() throws Exception {
        try (var f = new Fixture(section -> {}, 3072, 10)) {
            assertTrue(f.offer(0, stone(), light(), null));
            assertFalse(f.service.isBackpressured());
            var pending = new SectionRetryQueue();
            pending.submit(2, key -> {
                var result = f.service.ingestLoadedSection0(f.world, null, stone(), 2, 0, 0, light(), null);
                assertEquals(0, f.pool.tryRunAJob());
                assertFalse(f.service.isBackpressured());
                return result == IngestAdmission.RETRY;
            });
            assertEquals(1, pending.size());
            assertEquals(0, f.refs());
            assertEquals(0, f.service.getStats().arrayBytes());
            pending.tick(16, key -> {
                var gold = IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState());
                assertEquals(IngestAdmission.ACCEPTED,
                        f.service.ingestLoadedSection0(f.world, null, gold, 2, 0, 0, light(), null));
                return false;
            });
            assertEquals(0, f.pool.tryRunAJob());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(2));
            assertEquals(0, pending.size());
            assertEquals(0, f.refs());
            assertEquals(1, f.service.getStats().refused());
            assertEquals(0, f.service.getStats().overTarget());
        }
    }

    @Test void captureFailureAndClosedAdmissionDoNotRetryEvenAtCapacity() throws Exception {
        try (var f = new Fixture(section -> {}, 2048, 1)) {
            assertTrue(f.offer(0, stone(), light(), null));
            assertTrue(f.service.isBackpressured());
            assertEquals(IngestAdmission.REJECTED,
                    f.service.ingestLoadedSection0(f.world, null, null, 2, 0, 0, light(), null));
            assertEquals(1, f.refs());
            f.service.shutdown();
            f.stopped = true;
            assertEquals(IngestAdmission.REJECTED,
                    f.service.ingestLoadedSection0(f.world, null, stone(), 2, 0, 0, light(), null));
            assertEquals(0, f.refs());
            assertEquals(0, f.service.getStats().refused());
        }
    }

    @Test void intrinsicallyOversizedEditUsesFinalCaptureButOrdinaryBatchStillRefuses() throws Exception {
        try (var f = new Fixture(section -> {}, 1024, 10)) {
            var completions = new ArrayList<Boolean>();
            var batch = batch(completions);
            assertFalse(f.offer(0, stone(), light(), batch));
            assertTrue(completions.isEmpty());
            batch.taskDone(false);
            assertEquals(IngestAdmission.ACCEPTED,
                    f.service.ingestLoadedSection0(f.world, null, stone(), 2, 0, 0, light(), null));
            assertEquals(2, f.service.getStats().refused());
            assertEquals(1, f.service.getStats().overTarget());
            assertEquals(1, f.refs());
            assertEquals(0, f.pool.tryRunAJob());
            assertSame(Blocks.STONE.defaultBlockState(), f.read(2));
            assertEquals(0, f.refs());
            assertEquals(0, f.service.getStats().arrayBytes());
            assertEquals(List.of(false), completions);
        }
    }

    @Test void oneAttemptPerKeyPerTickAndUnavailableSourcesRetire() {
        var pending = new SectionRetryQueue();
        var reads = new ArrayList<Long>();
        pending.submit(0, key -> true);
        pending.submit(-1, key -> true);
        pending.tick(16, key -> { reads.add(key); return key == 0; });
        assertEquals(List.of(0L), reads);
        assertEquals(2, pending.size());
        pending.tick(16, key -> { reads.add(key); return false; });
        assertEquals(List.of(0L, -1L, 0L), reads);
        assertEquals(0, pending.size());
    }

    @Test void unloadKeepsLastVisibleStateAboveTargetAndRetiresOnlyThatColumn() throws Exception {
        try (var f = new Fixture(section -> {}, 2048, 1)) {
            var pending = new SectionRetryQueue();
            assertTrue(f.offer(0, stone(), light(), null));
            long a = SectionPos.asLong(2, 0, 0), b = SectionPos.asLong(2, -4, 0);
            long other = SectionPos.asLong(2, 0, 1);
            for (long key : new long[]{a, b, other}) pending.submit(key, ignored -> true);
            var finalReads = new ArrayList<Long>();
            pending.flushColumn(2, 0, -4, 20, key -> {
                finalReads.add(key);
                if (key == a) assertTrue(f.offer(2, IngestSnapshotTest.section(Blocks.GOLD_BLOCK.defaultBlockState()), light(), null));
            });
            assertEquals(List.of(b, a), finalReads);
            assertEquals(1, pending.size());
            assertEquals(1, f.service.getStats().overTarget());
            assertEquals(2, f.refs());
            assertEquals(0, f.pool.tryRunAJob());
            assertEquals(0, f.pool.tryRunAJob());
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(2));
            assertEquals(0, f.refs());
            pending.tick(16, key -> { assertEquals(other, key); return false; });
            assertEquals(0, pending.size());
        }
    }

    @Test void radiusChangeFlushesOnlyEvictionsAndWorldExitCannotLeakOldKeys() {
        var pending = new SectionRetryQueue();
        var reads = new ArrayList<Long>();
        for (long key : new long[]{1, 2, 3}) pending.submit(key, ignored -> true);
        pending.flushIf(key -> key != 2, reads::add);
        assertEquals(List.of(1L, 3L), reads);
        pending.flushIf(key -> true, reads::add);
        assertEquals(List.of(1L, 3L, 2L), reads);
        pending.submit(1, ignored -> true);
        pending.discard(1);
        pending.tick(16, key -> fail("a newer final snapshot must supersede the key"));
        pending.submit(1, ignored -> true);
        pending.clear();
        pending.tick(16, key -> fail("disabled source must not be replayed"));
        assertEquals(0, pending.size());
    }
}
