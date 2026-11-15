package me.cortex.voxy.commonImpl.compat.sable;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SableLightSubscriptionsTest {
    @Test void naturallyLoadedChunksReceiveDirtyUpdatesWithoutForceLoadingTickets() {
        var subscriptions = new SableLightSubscriptions();
        var ship = new SableLightSubscriptions.Sent();
        subscriptions.markDirty(9, 1);
        assertTrue(subscriptions.dirty.isEmpty());
        subscriptions.record(ship, 9, false);
        subscriptions.markDirty(9, 2);
        assertEquals(2, subscriptions.dirty.get(9));
        assertEquals(1, subscriptions.subscribers(9));
    }

    @Test void overlappingPlayersAndShipsRetainDirtUntilFinalUnsubscribe() {
        var subscriptions = new SableLightSubscriptions();
        var a = new SableLightSubscriptions.Sent();
        var b = new SableLightSubscriptions.Sent();
        subscriptions.record(a, 7, true);
        subscriptions.record(b, 7, false);
        subscriptions.markDirty(7, 12);
        subscriptions.release(a);
        assertEquals(1, subscriptions.subscribers(7));
        assertEquals(12, subscriptions.dirty.get(7));
        subscriptions.release(b);
        assertEquals(0, subscriptions.subscribers(7));
        assertFalse(subscriptions.dirty.containsKey(7));
        subscriptions.release(b);
        assertEquals(0, subscriptions.subscribers(7));
    }

    @Test void ringChangesAndRepeatedSendsDoNotMultiplySubscriptions() {
        var subscriptions = new SableLightSubscriptions();
        var ship = new SableLightSubscriptions.Sent();
        for (int i = 0; i < 20; i++) subscriptions.record(ship, 0, i % 2 == 0);
        assertEquals(1, subscriptions.subscribers(0));
        assertTrue(ship.fullSent.isEmpty());
        assertTrue(ship.lightSent.contains(0));
        subscriptions.remove(ship, 0); // Native view takes over or footprint moves away.
        assertEquals(0, subscriptions.subscribers(0));
        subscriptions.record(ship, 0, true); // Returning requires a new full packet.
        assertTrue(ship.fullSent.contains(0));
        assertTrue(ship.lightSent.isEmpty());
        assertEquals(1, subscriptions.subscribers(0));
    }

    @Test void levelsKeepIndependentSubscriptionsAndUpdates() {
        var first = new SableLightSubscriptions();
        var second = new SableLightSubscriptions();
        first.record(new SableLightSubscriptions.Sent(), 42, false);
        second.markDirty(42, 3);
        assertTrue(second.dirty.isEmpty());
        assertEquals(1, first.subscribers(42));
    }
}
