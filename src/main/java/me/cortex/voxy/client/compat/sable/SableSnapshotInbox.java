package me.cortex.voxy.client.compat.sable;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import java.util.LinkedHashMap;
import java.util.function.Supplier;

/** Client-thread state for one container. Creation ticks separate successive uses of a plot. */
public final class SableSnapshotInbox<T> {
    public record Sample<T>(int tick, T value, long receivedNanos) {}
    public record Stats(int active, int pending, long buffered, long replayed, long stale, long evicted) {}
    private final int capacity;
    private final long lifetimeNanos;
    private final Long2IntOpenHashMap acceptedTicks = new Long2IntOpenHashMap();
    private final LinkedHashMap<Long, Sample<T>> pending = new LinkedHashMap<>();
    private long buffered, replayed, stale, evicted;
    private boolean closed;

    public SableSnapshotInbox(int capacity, long lifetimeNanos) {
        if (capacity < 1 || lifetimeNanos < 1) throw new IllegalArgumentException();
        this.capacity = capacity;
        this.lifetimeNanos = lifetimeNanos;
    }

    /** True means deliver now. Only pending data needs an owned copy. */
    public boolean offer(long plot, int tick, long now, Supplier<T> copy) {
        if (this.closed) return false;
        if (this.acceptedTicks.containsKey(plot)) {
            if (!newer(tick, this.acceptedTicks.get(plot))) { this.stale++; return false; }
            this.acceptedTicks.put(plot, tick);
            return true;
        }
        this.expire(now);
        var previous = this.pending.get(plot);
        if (previous != null && !newer(tick, previous.tick())) { this.stale++; return false; }
        T value = copy.get();
        this.pending.remove(plot);
        if (this.pending.size() == this.capacity) { this.pending.pollFirstEntry(); this.evicted++; }
        this.pending.put(plot, new Sample<>(tick, value, now));
        this.buffered++;
        return false;
    }

    /** Called after the reliable creation handler installed its initial poses. */
    public Sample<T> start(long plot, int initialTick, long now) {
        if (this.closed) return null;
        this.expire(now);
        this.acceptedTicks.put(plot, initialTick);
        var sample = this.pending.remove(plot);
        if (sample == null) return null;
        if (!newer(sample.tick(), initialTick)) { this.stale++; return null; }
        this.acceptedTicks.put(plot, sample.tick());
        this.replayed++;
        return sample;
    }

    /** TCP fallback continues through Sable, but a later stale UDP packet must not undo it. */
    public void observeReliable(long plot, int tick) {
        if (this.acceptedTicks.containsKey(plot) && newer(tick, this.acceptedTicks.get(plot))) {
            this.acceptedTicks.put(plot, tick);
        }
    }

    public void remove(long plot) {
        this.acceptedTicks.remove(plot);
        this.pending.remove(plot);
    }

    public void expire(long now) {
        while (!this.pending.isEmpty()) {
            var first = this.pending.firstEntry();
            long age = now - first.getValue().receivedNanos();
            if (age >= 0 && age < this.lifetimeNanos) break;
            this.pending.pollFirstEntry(); this.evicted++;
        }
    }

    public void close() {
        this.closed = true;
        this.acceptedTicks.clear();
        this.pending.clear();
    }

    public Stats stats() { return new Stats(this.acceptedTicks.size(), this.pending.size(), this.buffered, this.replayed, this.stale, this.evicted); }
    private static boolean newer(int tick, int previous) { return tick - previous > 0; }
}
