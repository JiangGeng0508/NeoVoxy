package me.cortex.voxy.commonImpl;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class ColumnRetryQueueTest {
    // Equality is deliberately broader than identity, just like two successive worlds
    // can represent the same dimension without sharing their chunks or lifetime.
    private record Level(int dimension) {}
    private static final class Chunk {
        int version;
        boolean visible = true;
    }
    private record Attempt(Chunk chunk, int version, int first, boolean replayable) {}

    private final Level a = new Level(1), b = new Level(1);
    private final Chunk first = new Chunk(), second = new Chunk();
    private final List<Attempt> reads = new ArrayList<>();
    private int refused = -1;
    private final ColumnRetryQueue<Level, Chunk> queue = new ColumnRetryQueue<>((level, x, z) -> {
        var chunk = level == a && x == -4 && z == 6 ? first : second;
        return chunk.visible ? chunk : null;
    }, (chunk, from, replayable) -> {
        reads.add(new Attempt(chunk, chunk.version, from, replayable));
        return replayable ? refused : -1;
    });

    @Test void sameTickReadsLastEditOncePerExactWorldAndPosition() {
        for (int i = 0; i < 50; i++) {
            first.version = i;
            queue.mark(a, -4, 6, first);
        }
        queue.mark(b, -4, 6, second);
        queue.mark(a, 6, -4, second);
        second.version = 17;
        assertEquals(3, queue.size());
        assertTrue(reads.isEmpty());
        queue.tick(2);
        assertEquals(List.of(new Attempt(first, 49, 0, true), new Attempt(second, 17, 0, true)), reads);
        assertEquals(1, queue.size());
        queue.tick(2);
        assertEquals(3, reads.size());
        assertEquals(0, queue.size());
    }

    @Test void partialRefusalRotatesAndResumesButAnEditRestartsTheColumn() {
        queue.mark(a, -4, 6, first);
        queue.mark(b, -4, 6, second);
        refused = 3;
        queue.tick(8);
        assertEquals(1, reads.size(), "stop on first refusal");
        assertEquals(2, queue.size());
        refused = -1;
        queue.tick(1);
        assertSame(second, reads.getLast().chunk());
        first.version++;
        refused = 9;
        queue.tick(8);
        assertEquals(new Attempt(first, 1, 3, true), reads.getLast());
        assertEquals(1, queue.size());
        queue.mark(a, -4, 6, first);
        first.version++;
        refused = -1;
        queue.tick(8);
        assertEquals(new Attempt(first, 2, 0, true), reads.getLast());
        assertEquals(0, queue.size());
    }

    @Test void invisibleHolderWaitsForUnloadAndOnlyTheMissingSuffixIsForced() {
        queue.mark(a, -4, 6, first);
        queue.mark(b, -4, 6, second);
        refused = 7;
        queue.tick(8);
        first.visible = false;
        refused = -1;
        queue.tick(8);
        assertEquals(1, queue.size());
        assertEquals(2, reads.size());
        queue.unload(a, -4, 6, second);
        assertEquals(1, queue.size(), "a different incarnation cannot consume this cursor");
        first.version++;
        queue.unload(a, -4, 6, first);
        queue.unload(a, -4, 6, first);
        assertEquals(new Attempt(first, 1, 7, false), reads.getLast());
        assertEquals(3, reads.size());
        assertEquals(0, queue.size());
    }

    @Test void editDuringDemotionInvalidatesProgressAndShutdownUsesLastLiveSource() {
        queue.mark(a, -4, 6, first);
        refused = 4;
        queue.tick(8);
        first.visible = false;
        queue.mark(a, -4, 6, null);
        queue.mark(b, 2, 5, null);
        first.version = 42;
        queue.mark(b, -4, 6, second);
        queue.flushLevel(b);
        assertEquals(new Attempt(second, 0, 0, false), reads.getLast());
        assertEquals(1, queue.size());
        queue.close();
        assertEquals(new Attempt(first, 42, 0, false), reads.getLast());
        queue.mark(a, -4, 6, first);
        queue.close();
        assertEquals(3, reads.size());
        assertEquals(0, queue.size());
    }

    @Test void replacementCannotInheritAnotherChunksProgress() {
        queue.mark(a, -4, 6, first);
        refused = 5;
        queue.tick(8);
        var replacement = new Chunk();
        queue.mark(a, -4, 6, replacement);
        queue.unload(a, -4, 6, first);
        assertEquals(1, queue.size());
        queue.unload(a, -4, 6, replacement);
        assertEquals(new Attempt(replacement, 0, 0, false), reads.getLast());
        assertEquals(0, queue.size());
    }

    @Test void disabledQueueDiscardsKeysAndNewEventsCanResume() {
        queue.mark(a, -4, 6, first);
        queue.clear();
        queue.tick(8);
        queue.unload(a, -4, 6, first);
        assertTrue(reads.isEmpty());
        queue.mark(a, -4, 6, first);
        queue.tick(8);
        assertEquals(1, reads.size());
    }

    @Test void invisibleColumnDoesNotBlockOthersAndCanResumeAfterPromotion() {
        queue.mark(a, -4, 6, first);
        refused = 6;
        queue.tick(8);
        first.visible = false;
        queue.mark(b, -4, 6, second);
        refused = -1;
        queue.tick(8);
        assertEquals(1, queue.size());
        assertEquals(new Attempt(second, 0, 0, true), reads.getLast());
        first.visible = true;
        queue.tick(8);
        assertEquals(new Attempt(first, 0, 6, true), reads.getLast());
        assertEquals(0, queue.size());
    }

    @Test void reentrantEditWinsOverStaleRefusalAndCloseRejectsNewMarks() {
        class Source implements ColumnRetryQueue.Capture<Chunk> {
            final ColumnRetryQueue<Level, Chunk> pending = new ColumnRetryQueue<>((level, x, z) -> first, this);

            @Override public int submit(Chunk chunk, int from, boolean replayable) {
                reads.add(new Attempt(chunk, chunk.version++, from, replayable));
                pending.mark(a, -4, 6, first);
                return replayable ? 4 : -1;
            }
        }
        var pending = new Source().pending;
        pending.mark(a, -4, 6, first);
        pending.tick(8);
        pending.close();
        assertEquals(List.of(new Attempt(first, 0, 0, true), new Attempt(first, 1, 0, false)), reads);
        assertEquals(0, pending.size());
    }

    @Test void clientEditRestartsOnlyItsOwnSlotAndSuccessfulFinalSnapshotRetiresIt() {
        assertFalse(queue.restart(a, -4, 6, first), "an edit alone must not enqueue a column");
        queue.mark(a, -4, 6, first);
        refused = 3;
        queue.tick(1);
        assertFalse(queue.restart(a, -4, 6, second));
        assertFalse(queue.restart(b, -4, 6, first));
        queue.tick(1);
        assertEquals(3, reads.getLast().first);
        assertTrue(queue.restart(a, -4, 6, first));
        first.version++;
        queue.tick(1);
        assertEquals(new Attempt(first, 1, 0, true), reads.getLast());
        queue.discard(a, -4, 6, second);
        assertEquals(1, queue.size());
        queue.discard(a, -4, 6, first);
        queue.unload(a, -4, 6, first);
        assertEquals(3, reads.size(), "final snapshot already covers this suffix");
        assertEquals(0, queue.size());
    }

    @Test void clientResizeUsesOutgoingIdentityAndKeepsRetainedAndOtherWorldCursors() {
        queue.mark(a, -4, 6, first);
        refused = 5;
        queue.tick(1);
        queue.mark(a, 7, 8, second);
        queue.mark(b, -4, 6, second);
        ColumnRetryQueue.Lookup<Level, Chunk> old = (level, x, z) -> x == -4 ? first : second;
        queue.flushEvicted(a, old, old);
        assertEquals(3, queue.size());
        queue.flushEvicted(a, old, (level, x, z) -> second);
        assertEquals(new Attempt(first, 0, 5, false), reads.getLast());
        assertEquals(2, queue.size());
        queue.flushEvicted(a, old, (level, x, z) -> null);
        assertEquals(new Attempt(second, 0, 0, false), reads.getLast());
        assertEquals(1, queue.size());
        queue.flushLevel(a);
        assertEquals(1, queue.size());
        queue.close();
        assertEquals(0, queue.size());
        assertEquals(4, reads.size());
    }

    @Test void clientSubmitKeepsAnImmediateFastPathAndCoalescesWhileBlocked() {
        queue.submit(a, -4, 6, first);
        assertEquals(1, reads.size());
        assertEquals(0, queue.size());
        refused = 3;
        queue.submit(a, -4, 6, first);
        for (int i = 0; i < 50; i++) queue.submit(b, -4, 6, second);
        assertEquals(2, reads.size());
        assertEquals(2, queue.size());
        refused = -1;
        queue.tick(1);
        assertEquals(new Attempt(first, 0, 3, true), reads.getLast());
        queue.close();
        assertEquals(new Attempt(second, 0, 0, false), reads.getLast());
        queue.submit(a, -4, 6, first);
        assertEquals(4, reads.size());
        assertEquals(0, queue.size());
    }
}
