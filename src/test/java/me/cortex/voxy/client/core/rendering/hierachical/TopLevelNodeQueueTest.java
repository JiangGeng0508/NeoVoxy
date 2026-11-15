package me.cortex.voxy.client.core.rendering.hierachical;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TopLevelNodeQueueTest {
    @Test void concurrentCameraUpdatesAndConsumerKeepFinalSetAndWorkCount() throws Exception {
        var work = new AtomicInteger();
        var done = new AtomicBoolean();
        var queue = new TopLevelNodeQueue(work::addAndGet);
        var desired = new HashSet<Long>();
        var delivered = new HashSet<Long>();
        try (var pool = Executors.newFixedThreadPool(2)) {
            var producer = pool.submit(() -> {
                var random = new Random(312);
                try {
                    for (int i = 0; i < 50_000; i++) {
                        long key = random.nextInt(5000);
                        if (desired.remove(key)) queue.remove(key);
                        else { desired.add(key); queue.add(key); }
                    }
                } finally { done.set(true); }
            });
            var consumer = pool.submit(() -> {
                var batch = new TopLevelNodeQueue.Batch();
                while (!done.get() || queue.hasPending()) {
                    apply(queue, batch, delivered);
                    assertTrue(work.addAndGet(-batch.count) >= 0);
                }
            });
            producer.get(5, TimeUnit.SECONDS);
            consumer.get(5, TimeUnit.SECONDS);
        }
        assertEquals(desired, delivered);
        assertEquals(0, work.get());
    }

    @Test void workCountIncludesClaimedBatchAndSettlesCancellationAndClose() {
        var work = new java.util.concurrent.atomic.AtomicInteger();
        var queue = new TopLevelNodeQueue(work::addAndGet);
        queue.add(1); queue.add(1); queue.add(2); queue.remove(2);
        assertEquals(1, work.get());
        var batch = new TopLevelNodeQueue.Batch();
        assertEquals(1, queue.drain(batch));
        assertEquals(1, work.get(), "claiming must not report running work as complete");
        queue.remove(1);
        assertEquals(2, work.get(), "inverse of claimed addition needs a separate operation");
        work.addAndGet(-batch.count);
        queue.close();
        assertEquals(0, work.get());
    }

    @Test void boundedBatchesRetainTailAndPrioritizeRemovals() {
        var queue = new TopLevelNodeQueue();
        for (int i = 0; i < 2000; i++) queue.add(i);
        for (int i = 3000; i < 3500; i++) queue.remove(i);
        var batch = new TopLevelNodeQueue.Batch();
        assertEquals(256, queue.drain(batch));
        assertEquals(256, batch.removals);
        assertEquals(3000, batch.positions[0]);
        assertEquals(2000, queue.stats().additions());
        assertEquals(244, queue.stats().removals());
        assertEquals(256, queue.drain(batch));
        assertEquals(244, batch.removals);
        assertEquals(3256, batch.positions[0]);
        assertEquals(0, batch.positions[244]);
        int total = 512;
        while (queue.hasPending()) {
            int count = queue.drain(batch);
            assertTrue(count > 0 && count <= 256);
            total += count;
        }
        assertEquals(2500, total);
        assertEquals(0, queue.drain(batch));
        assertEquals(0, batch.removals);
    }

    @Test void oppositeUpdatesCancelButUpdatesAfterDrainSurvive() {
        var queue = new TopLevelNodeQueue();
        var batch = new TopLevelNodeQueue.Batch();
        queue.add(0); queue.add(0); queue.remove(0);
        queue.remove(-1); queue.add(-1);
        assertFalse(queue.hasPending());
        assertEquals(3, queue.stats().coalesced());
        queue.add(Long.MIN_VALUE);
        assertEquals(1, queue.drain(batch));
        queue.remove(Long.MIN_VALUE);
        assertTrue(queue.hasPending());
        assertEquals(1, queue.drain(batch));
        assertEquals(1, batch.removals);
        assertEquals(Long.MIN_VALUE, batch.positions[0]);
    }

    @Test void pressureAndActualArrayAccountingSurviveDrainAndClose() {
        var queue = new TopLevelNodeQueue();
        long initial = queue.stats().heapArrayBytes();
        for (int i = 0; i < TopLevelNodeQueue.PRESSURE_TARGET; i++) queue.add(i);
        assertEquals(1.0, queue.stats().pressure());
        long allocated = queue.stats().heapArrayBytes();
        assertTrue(allocated > initial);
        var batch = new TopLevelNodeQueue.Batch();
        while (queue.hasPending()) queue.drain(batch);
        assertEquals(0, queue.stats().pressure());
        assertEquals(allocated, queue.stats().heapArrayBytes(), "retained capacity is still accounted");
        assertEquals(2048, queue.stats().scratchBytes());
        queue.add(10);
        queue.close();
        assertFalse(queue.hasPending());
        assertTrue(queue.stats().heapArrayBytes() < allocated);
        assertThrows(IllegalStateException.class, () -> queue.add(11));
        assertThrows(IllegalStateException.class, () -> queue.remove(11));
    }

    @Test void randomDesiredSetChangesAndPartialDrainsConvergeWithoutLostNodes() {
        var queue = new TopLevelNodeQueue();
        var desired = new HashSet<Long>();
        var delivered = new HashSet<Long>();
        var random = new Random(741);
        var batch = new TopLevelNodeQueue.Batch();
        for (int round = 0; round < 50; round++) {
            for (int i = 0; i < 2000; i++) {
                long key = random.nextInt(5000) - 2500;
                if (desired.remove(key)) queue.remove(key);
                else { desired.add(key); queue.add(key); }
            }
            apply(queue, batch, delivered);
        }
        while (queue.hasPending()) apply(queue, batch, delivered);
        assertEquals(desired, delivered);
    }

    private static void apply(TopLevelNodeQueue queue, TopLevelNodeQueue.Batch batch, HashSet<Long> delivered) {
        queue.drain(batch);
        for (int i = 0; i < batch.count; i++) {
            if (i < batch.removals) assertTrue(delivered.remove(batch.positions[i]), "remove existing node");
            else assertTrue(delivered.add(batch.positions[i]), "add new node");
        }
    }
}
