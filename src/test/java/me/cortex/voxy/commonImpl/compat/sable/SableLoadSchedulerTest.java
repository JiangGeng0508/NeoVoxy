package me.cortex.voxy.commonImpl.compat.sable;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static me.cortex.voxy.commonImpl.compat.sable.SableLoadScheduler.Type.*;
import static org.junit.jupiter.api.Assertions.*;

class SableLoadSchedulerTest {
    private static LongSet set(long... values) { return new LongLinkedOpenHashSet(values); }

    private static final class Fixture implements SableLoadScheduler.Operations {
        final LongSet ticking = set(), full = set(), holding = set(), nativeChunks = set();
        final SableLoadScheduler scheduler = new SableLoadScheduler(ticking, full, holding);
        final List<String> events = new ArrayList<>();
        @Override public boolean isChunkPresent(long chunk) { return nativeChunks.contains(chunk); }
        @Override public void acquire(SableLoadScheduler.Type type, long chunk) { events.add("+" + type + chunk); }
        @Override public void release(SableLoadScheduler.Type type, long chunk) { events.add("-" + type + chunk); }
        int tick(long tick, int budget) { return scheduler.apply(tick, budget, true, this); }
    }

    @Test void threeTypesShareBudgetAndRepeatedCallsCannotSpendItTwice() {
        var f = new Fixture();
        f.scheduler.targets(set(1, 2), set(3, 4), set(5, 6));
        assertEquals(3, f.tick(10, 3));
        assertEquals(List.of("+HOLDING5", "+TICKING1", "+FULL3"), f.events);
        assertEquals(0, f.tick(10, 3));
        assertEquals(3, f.tick(11, 3));
        assertEquals(set(1, 2), f.ticking);
        assertEquals(set(3, 4), f.full);
        assertEquals(set(5, 6), f.holding);
        assertEquals(0, f.tick(12, 3));
    }

    @Test void targetRebuildKeepsOldPendingWorkAheadOfNewWork() {
        var f = new Fixture();
        f.scheduler.targets(set(1, 2, 3, 4), set(), set());
        assertEquals(1, f.tick(1, 1));
        f.scheduler.targets(set(9, 8, 7, 4, 3, 2, 1), set(), set());
        for (int i = 2; i <= 7; i++) assertEquals(1, f.tick(i, 1));
        assertEquals(List.of("+TICKING1", "+TICKING2", "+TICKING3", "+TICKING4",
                "+TICKING9", "+TICKING8", "+TICKING7"), f.events);
    }

    @Test void bothTierTransitionsKeepOldTicketUntilReplacementIsAdmitted() {
        for (boolean promote : new boolean[]{true, false}) {
            var f = new Fixture();
            (promote ? f.full : f.ticking).add(7);
            f.scheduler.targets(promote ? set(7) : set(), promote ? set() : set(7), set(1));
            assertEquals(1, f.tick(1, 1), "holding request consumes this tick's budget");
            assertTrue((promote ? f.full : f.ticking).contains(7));
            assertEquals(1, f.tick(2, 1));
            assertEquals(promote ? List.of("+HOLDING1", "+TICKING7", "-FULL7")
                    : List.of("+HOLDING1", "+FULL7", "-TICKING7"), f.events);
            assertTrue(f.scheduler.hasTicket(7));
        }
    }

    @Test void pausedAdmissionStillReleasesStaleTicketsAndWaitsForNativeHoldingOwner() {
        var f = new Fixture();
        f.ticking.add(1); f.full.add(2); f.holding.add(3); f.nativeChunks.add(3);
        f.scheduler.targets(set(4), set(), set());
        assertEquals(0, f.scheduler.apply(1, 4, false, f));
        assertEquals(List.of("-TICKING1", "-FULL2"), f.events);
        assertFalse(f.scheduler.hasTicket(1));
        assertTrue(f.holding.contains(3));
        f.nativeChunks.clear();
        assertEquals(0, f.scheduler.apply(2, 4, false, f));
        assertEquals("-HOLDING3", f.events.getLast());
        assertTrue(f.holding.isEmpty());
        assertEquals(1, f.tick(3, 4));
        assertTrue(f.ticking.contains(4));
    }

    @Test void disappearedHoldingRequestsRetryAndNativeLoadsDoNotConsumeBudget() {
        var f = new Fixture();
        f.nativeChunks.add(1);
        f.scheduler.targets(set(3), set(), set(1, 2));
        assertEquals(2, f.tick(1, 2));
        assertEquals(List.of("+HOLDING2", "+TICKING3"), f.events);
        f.scheduler.retryMissingHolding(set());
        assertEquals(0, f.tick(1, 2), "retry still shares this tick's budget");
        assertEquals(1, f.tick(2, 2));
        assertEquals("+HOLDING2", f.events.getLast());
        f.nativeChunks.clear();
        f.scheduler.targets(set(3), set(), set(1, 2));
        assertEquals(1, f.tick(3, 2));
        assertEquals("+HOLDING1", f.events.getLast());
    }

    @Test void failedAcquisitionRetainsCleanupOwnershipAndDoesNotRemoveOldTier() {
        var f = new Fixture();
        f.full.add(1);
        f.scheduler.targets(set(1), set(), set());
        var failure = new IllegalStateException("side effect then failure");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> f.scheduler.apply(1, 1, true,
                new SableLoadScheduler.Operations() {
                    public boolean isChunkPresent(long chunk) { return false; }
                    public void acquire(SableLoadScheduler.Type type, long chunk) { throw failure; }
                    public void release(SableLoadScheduler.Type type, long chunk) { fail("old ticket removed on failure"); }
                })));
        assertTrue(f.full.contains(1));
        assertTrue(f.ticking.contains(1), "potential partial acquisition remains owned for cleanup");
        f.scheduler.targets(set(), set(), set());
        f.scheduler.apply(1, 1, false, f);
        assertTrue(f.full.isEmpty()); assertTrue(f.ticking.isEmpty());
        assertEquals(List.of("-TICKING1", "-FULL1"), f.events);
    }

    @Test void largePlanConvergesWithinBudgetAndCancelledTargetsNeverLoad() {
        var f = new Fixture();
        var desired = new LongOpenHashSet();
        for (int i = 0; i < 10_000; i++) desired.add(i);
        f.scheduler.targets(desired, set(), set());
        assertEquals(4, f.tick(1, 4));
        for (int i = 0; i < 1000; i++) desired.remove(i);
        f.scheduler.targets(desired, set(), set());
        for (int tick = 2; tick < 2300; tick++) assertTrue(f.tick(tick, 4) <= 4);
        assertEquals(desired, f.ticking);
        assertTrue(f.full.isEmpty());
    }

    @Test void failedReleaseStillCleansOtherTicketsAndRetainsOnlyRetryOwnership() {
        var f = new Fixture();
        f.ticking.addAll(set(1, 2)); f.full.add(3); f.holding.add(4);
        f.scheduler.targets(set(), set(), set());
        var failure = new IllegalStateException("release failed");
        assertSame(failure, assertThrows(IllegalStateException.class, () -> f.scheduler.apply(1, 4, false,
                new SableLoadScheduler.Operations() {
                    public boolean isChunkPresent(long chunk) { return false; }
                    public void acquire(SableLoadScheduler.Type type, long chunk) { fail("unexpected request"); }
                    public void release(SableLoadScheduler.Type type, long chunk) {
                        if (chunk == 1) throw failure;
                        f.release(type, chunk);
                    }
                })));
        assertEquals(set(1), f.ticking);
        assertTrue(f.full.isEmpty()); assertTrue(f.holding.isEmpty());
        f.scheduler.apply(2, 4, false, f);
        assertTrue(f.ticking.isEmpty());
        assertEquals(List.of("-HOLDING4", "-TICKING2", "-FULL3", "-TICKING1"), f.events);
    }
}
