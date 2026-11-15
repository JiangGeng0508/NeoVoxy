package me.cortex.voxy.client.core.rendering.hierachical;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;

import java.util.function.IntConsumer;

/** Coalesced top-level changes, delivered in bounded batches with removals first. */
public final class TopLevelNodeQueue {
    static final int BATCH_SIZE = 256;
    static final int PRESSURE_TARGET = 8192;

    private static final class PendingSet extends LongLinkedOpenHashSet {
        long arrayBytes() { return (long) (this.key.length + this.link.length) * Long.BYTES; }
    }

    static final class Batch {
        final long[] positions = new long[BATCH_SIZE];
        int removals;
        int count;
    }

    public record Stats(int additions, int removals, long heapArrayBytes, long scratchBytes, long coalesced) {
        public double pressure() { return (additions + removals) / (double) PRESSURE_TARGET; }
    }

    private final PendingSet additions = new PendingSet();
    private final PendingSet removals = new PendingSet();
    private final IntConsumer workChanged;
    private boolean closed;
    private long coalesced;

    TopLevelNodeQueue() { this(delta -> {}); }

    TopLevelNodeQueue(IntConsumer workChanged) { this.workChanged = workChanged; }

    synchronized void add(long position) {
        this.update(position, this.additions, this.removals);
    }

    synchronized void remove(long position) {
        this.update(position, this.removals, this.additions);
    }

    private void update(long position, PendingSet target, PendingSet opposite) {
        if (this.closed) throw new IllegalStateException("Top-level queue closed");
        if (opposite.remove(position)) {
            this.coalesced++;
            this.workChanged.accept(-1);
        } else if (target.add(position)) {
            this.workChanged.accept(1);
        } else {
            this.coalesced++;
        }
    }

    synchronized int drain(Batch batch) {
        batch.count = 0;
        drain(this.removals, batch);
        batch.removals = batch.count;
        drain(this.additions, batch);
        return batch.count;
    }

    private static void drain(PendingSet set, Batch batch) {
        // Linked iteration avoids rescanning empty hash slots and iterator removal does not rehash.
        var iterator = set.iterator();
        while (batch.count < batch.positions.length && iterator.hasNext()) {
            batch.positions[batch.count++] = iterator.nextLong();
            iterator.remove();
        }
    }

    synchronized boolean hasPending() { return !this.additions.isEmpty() || !this.removals.isEmpty(); }

    synchronized Stats stats() {
        return new Stats(this.additions.size(), this.removals.size(),
                this.additions.arrayBytes() + this.removals.arrayBytes(), BATCH_SIZE * Long.BYTES, this.coalesced);
    }

    synchronized void close() {
        this.closed = true;
        this.workChanged.accept(-this.additions.size() - this.removals.size());
        this.additions.clear();
        this.removals.clear();
        this.additions.trim();
        this.removals.trim();
    }
}
