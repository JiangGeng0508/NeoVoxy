package me.cortex.voxy.client.compat.sable;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SableSnapshotInboxTest {
    private static SableSnapshotInbox<String> inbox() { return new SableSnapshotInbox<>(3, 100); }
    @Test void earlySnapshotsWaitForCreationAndOnlyNewestIsReplayed() {
        var inbox = inbox();
        assertFalse(inbox.offer(7, 12, 0, () -> "first"));
        assertFalse(inbox.offer(7, 14, 1, () -> "latest"));
        assertFalse(inbox.offer(7, 13, 2, () -> { fail("older packet must not allocate a copy"); return "old"; }));
        assertEquals("latest", inbox.start(7, 10, 3).value());
        assertEquals(0, inbox.stats().pending());
        assertEquals(1, inbox.stats().replayed());
        assertFalse(inbox.offer(7, 13, 4, () -> "late"));
        assertTrue(inbox.offer(7, 15, 5, () -> { fail("live snapshots need no buffered copy"); return "live"; }));
    }

    @Test void reliableInitialPosesSupersedeMatchingOrOlderPendingData() {
        for (int tick : new int[]{9, 10}) {
            var inbox = inbox();
            inbox.offer(7, tick, 0, () -> "old");
            assertNull(inbox.start(7, 10, 1));
            assertFalse(inbox.offer(7, 10, 2, () -> "duplicate"));
            assertTrue(inbox.offer(7, 11, 3, () -> "next"));
        }
    }

    @Test void deletionAndPlotReuseRejectPacketsFromPreviousLifetime() {
        var inbox = inbox();
        inbox.start(7, 10, 0);
        assertTrue(inbox.offer(7, 11, 1, () -> "live"));
        inbox.remove(7);
        assertEquals(0, inbox.stats().active());
        inbox.offer(7, 12, 2, () -> "late after removal");
        assertNull(inbox.start(7, 30, 3));
        assertFalse(inbox.offer(7, 13, 4, () -> "old plot occupant"));
        assertTrue(inbox.offer(7, 31, 5, () -> "new occupant"));
        inbox.offer(8, 40, 6, () -> "never created");
        inbox.remove(8);
        assertEquals(0, inbox.stats().pending());
    }

    @Test void fallbackTcpAdvancesTheUdpFloorWithoutRegisteringUnknownPlots() {
        var inbox = inbox();
        inbox.observeReliable(7, 100);
        assertEquals(0, inbox.stats().active());
        inbox.start(7, 10, 0);
        inbox.observeReliable(7, 20);
        inbox.observeReliable(7, 15);
        assertFalse(inbox.offer(7, 19, 0, () -> "stale UDP"));
        assertTrue(inbox.offer(7, 21, 0, () -> "new UDP"));
    }

    @Test void pendingCapacityAndExpiryBoundUnknownPlotRetention() {
        var inbox = inbox();
        for (int i = 0; i < 10_000; i++) inbox.offer(i, i, i, () -> "pose");
        assertEquals(3, inbox.stats().pending());
        assertNull(inbox.start(0, -1, 10_000));
        inbox.expire(10_100);
        assertEquals(0, inbox.stats().pending());
        inbox.offer(20, 1, 11_000, () -> "expired");
        assertNull(inbox.start(20, 0, 11_100));
        inbox.offer(21, 1, 12_000, () -> "clock rollback");
        inbox.expire(11_999);
        assertEquals(0, inbox.stats().pending());
    }

    @Test void containersNeverShareWorldStateEvenAtIdenticalPlotAndTick() {
        var oldWorld = inbox();
        var newWorld = inbox();
        oldWorld.offer(0, 20, 0, () -> "old world");
        assertNull(newWorld.start(0, 10, 1));
        assertEquals(1, oldWorld.stats().pending());
        assertEquals(0, newWorld.stats().pending());
        assertTrue(newWorld.offer(0, 11, 2, () -> "new world"));
    }

    @Test void tickWrapDoesNotAdmitOldPackets() {
        var inbox = inbox();
        inbox.start(0, Integer.MAX_VALUE, 0);
        assertTrue(inbox.offer(0, Integer.MIN_VALUE, 1, () -> "next tick"));
        assertFalse(inbox.offer(0, Integer.MAX_VALUE, 2, () -> "previous tick"));
    }

    @Test void discardedWorldReleasesStateAndCannotAcceptLateWork() {
        var inbox = inbox();
        inbox.start(0, 10, 0);
        inbox.offer(1, 20, 0, () -> "pending");
        inbox.close();
        assertEquals(0, inbox.stats().active());
        assertEquals(0, inbox.stats().pending());
        assertFalse(inbox.offer(1, 30, 1, () -> { fail("closed world must not retain packet"); return "late"; }));
        assertNull(inbox.start(1, 10, 2));
        inbox.observeReliable(0, 40);
        assertEquals(0, inbox.stats().active());
    }
}
