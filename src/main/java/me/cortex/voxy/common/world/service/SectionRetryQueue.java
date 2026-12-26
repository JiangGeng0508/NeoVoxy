package me.cortex.voxy.common.world.service;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.SectionPos;

import java.util.function.LongConsumer;
import java.util.function.LongPredicate;

/** One level, accessed on its tick thread. Never retain a capture closure, chunk or world reference. */
public final class SectionRetryQueue {
    private final LongLinkedOpenHashSet pending = new LongLinkedOpenHashSet();

    public int size() { return pending.size(); }
    public void discard(long key) { pending.remove(key); }
    public void clear() { pending.clear(); }

    /** A backlog gets first use of newly available capacity, even under a continuous stream of edits. */
    public void submit(long key, LongPredicate needsRetry) {
        if (!pending.isEmpty() || needsRetry.test(key)) pending.add(key);
    }

    /** Rotate refusals behind the other positions. Never spin on a refused key in the same tick. */
    public void tick(int budget, LongPredicate needsRetry) {
        int attempts = Math.min(budget, pending.size());
        for (int i = 0; i < attempts && !pending.isEmpty(); i++) {
            long key = pending.removeFirstLong();
            if (needsRetry.test(key)) {
                // One failed capture is enough to show pressure. Give the next key first
                // chance next tick, without building the rest of this tick's snapshots.
                pending.add(key);
                break;
            }
        }
    }

    /** The caller still has the outgoing chunk. Avoid a full backlog scan on each unload. */
    public void flushColumn(int x, int z, int minY, int maxY, LongConsumer capture) {
        if (pending.isEmpty()) return;
        for (int y = minY; y < maxY; y++) {
            long key = SectionPos.asLong(x, y, z);
            if (pending.remove(key)) capture.accept(key);
        }
    }

    public void flushIf(LongPredicate leaving, LongConsumer capture) {
        var iterator = pending.iterator();
        while (iterator.hasNext()) {
            long key = iterator.nextLong();
            if (leaving.test(key)) {
                iterator.remove();
                capture.accept(key);
            }
        }
    }
}
