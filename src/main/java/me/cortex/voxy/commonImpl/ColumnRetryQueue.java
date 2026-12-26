package me.cortex.voxy.commonImpl;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.List;

/** Owned by one level thread. Hold the level until unload, but never pin a chunk, engine or snapshot. */
public final class ColumnRetryQueue<L, C> {
    @FunctionalInterface public interface Lookup<L, C> {
        C current(L level, int x, int z);
    }

    @FunctionalInterface public interface Capture<C> {
        /** First refused section index, or -1 when the column needs no further attempts. */
        int submit(C chunk, int first, boolean replayable);
    }

    private record Key<L>(L level, int x, int z) {
        @Override public boolean equals(Object other) {
            return other instanceof Key<?> key && level == key.level && x == key.x && z == key.z;
        }

        @Override public int hashCode() {
            return (System.identityHashCode(level) * 31 + x) * 31 + z;
        }
    }

    private static final class Cursor<C> {
        final WeakReference<C> source;
        int first;

        Cursor(C chunk) { source = new WeakReference<>(chunk); }
    }

    private final LinkedHashMap<Key<L>, Cursor<C>> pending = new LinkedHashMap<>();
    private final Lookup<L, C> lookup;
    private final Capture<C> capture;
    private boolean closed;

    public ColumnRetryQueue(Lookup<L, C> lookup, Capture<C> capture) {
        this.lookup = lookup;
        this.capture = capture;
    }

    public int size() { return pending.size(); }
    public void clear() { pending.clear(); }

    /** Try a known live source immediately unless older columns are already waiting. */
    public void submit(L level, int x, int z, C chunk) {
        if (closed) return;
        if (!pending.isEmpty()) {
            mark(level, x, z, chunk);
            return;
        }
        int retry = capture.submit(chunk, 0, true);
        if (retry >= 0 && !closed) {
            var cursor = new Cursor<>(chunk);
            cursor.first = retry;
            pending.putIfAbsent(new Key<>(level, x, z), cursor);
        }
    }

    /** A section edit can invalidate an accepted prefix, but must not start a new column. */
    public boolean restart(L level, int x, int z, C chunk) {
        if (pending.isEmpty()) return false;
        var cursor = pending.get(new Key<>(level, x, z));
        if (cursor == null || !cursor.source.refersTo(chunk)) return false;
        cursor.first = 0;
        return true;
    }

    /** Defer even the first read to the end of the tick. An edit can change an accepted prefix. */
    void mark(L level, int x, int z, C chunk) {
        if (closed) return;
        var key = new Key<>(level, x, z);
        var cursor = pending.get(key);
        if (chunk != null && (cursor == null || !cursor.source.refersTo(chunk))) {
            pending.put(key, new Cursor<>(chunk));
        } else if (cursor != null) {
            cursor.first = 0;
        }
    }

    public void tick(int budget) {
        int count = Math.min(budget, pending.size());
        for (int i = 0; i < count && !pending.isEmpty(); i++) {
            var entry = pending.pollFirstEntry();
            var key = entry.getKey();
            var cursor = entry.getValue();
            C chunk = lookup.current(key.level, key.x, key.z);
            if (chunk == null) {
                // A demoted holder can disappear from getChunkNow before ChunkEvent.Unload.
                // Wait for that event or promotion, without requesting a ticket.
                if (!cursor.source.refersTo(null)) pending.putIfAbsent(key, cursor);
                continue;
            }
            if (!cursor.source.refersTo(chunk)) cursor = new Cursor<>(chunk);
            int retry = capture.submit(chunk, cursor.first, true);
            if (retry >= 0) {
                cursor.first = retry;
                // Do not overwrite an edit raised during capture, or spin on a full queue.
                pending.putIfAbsent(key, cursor);
                break;
            }
        }
    }

    private Cursor<C> remove(L level, int x, int z, C outgoing) {
        if (pending.isEmpty()) return null;
        var key = new Key<>(level, x, z);
        var cursor = pending.get(key);
        return cursor != null && cursor.source.refersTo(outgoing) ? pending.remove(key) : null;
    }

    /** A successful full, final snapshot already covered this exact source. */
    public void discard(L level, int x, int z, C chunk) {
        remove(level, x, z, chunk);
    }

    public void unload(L level, int x, int z, C outgoing) {
        var cursor = remove(level, x, z, outgoing);
        if (cursor != null) capture.submit(outgoing, cursor.first, false);
    }

    /** A client view resize swaps the entire ring without individual unload callbacks. */
    public void flushEvicted(L level, Lookup<L, C> previous, Lookup<L, C> retained) {
        for (var key : List.copyOf(pending.keySet())) {
            if (key.level != level) continue;
            C old = previous.current(level, key.x, key.z);
            if (old != null && old != retained.current(level, key.x, key.z)) {
                unload(level, key.x, key.z, old);
            }
        }
    }

    public void flushLevel(L level) {
        for (var key : List.copyOf(pending.keySet())) {
            if (key.level == level) flush(key);
        }
    }

    void close() {
        closed = true;
        while (!pending.isEmpty()) flush(pending.firstEntry().getKey());
    }

    private void flush(Key<L> key) {
        var cursor = pending.remove(key);
        if (cursor == null) return;
        // ServerStoppingEvent precedes the unload loop. The holder still owns the
        // source even when it has left the visible chunk map.
        C chunk = lookup.current(key.level, key.x, key.z);
        if (chunk == null) chunk = cursor.source.get();
        if (chunk != null) capture.submit(chunk, cursor.source.refersTo(chunk) ? cursor.first : 0, false);
    }
}
