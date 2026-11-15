package me.cortex.voxy.commonImpl.compat.sable;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

/** Per-level subscriptions to successfully sent chunks, independent of force-loading tickets. */
final class SableLightSubscriptions {
    static class Sent {
        final LongOpenHashSet fullSent = new LongOpenHashSet();
        final LongOpenHashSet lightSent = new LongOpenHashSet();
    }

    private final Long2IntOpenHashMap counts = new Long2IntOpenHashMap();
    final Long2LongOpenHashMap dirty = new Long2LongOpenHashMap();

    void record(Sent sent, long chunk, boolean full) {
        boolean alreadySent = sent.fullSent.contains(chunk) || sent.lightSent.contains(chunk);
        if (full) {
            sent.fullSent.add(chunk);
            sent.lightSent.remove(chunk);
        } else {
            sent.lightSent.add(chunk);
            sent.fullSent.remove(chunk);
        }
        if (!alreadySent) this.counts.addTo(chunk, 1);
    }

    void remove(Sent sent, long chunk) {
        boolean full = sent.fullSent.remove(chunk), light = sent.lightSent.remove(chunk);
        if (full || light) this.unsubscribe(chunk);
    }

    void release(Sent sent) {
        for (long chunk : sent.fullSent) this.unsubscribe(chunk);
        for (long chunk : sent.lightSent) this.unsubscribe(chunk);
        sent.fullSent.clear();
        sent.lightSent.clear();
    }

    void unsubscribe(long chunk) {
        int count = this.counts.get(chunk);
        if (count > 1) {
            this.counts.put(chunk, count - 1);
        } else {
            this.counts.remove(chunk);
            this.dirty.remove(chunk);
        }
    }

    void markDirty(long chunk, long tick) {
        if (this.counts.containsKey(chunk)) this.dirty.put(chunk, tick);
    }

    int subscribers(long chunk) { return this.counts.get(chunk); }
}
