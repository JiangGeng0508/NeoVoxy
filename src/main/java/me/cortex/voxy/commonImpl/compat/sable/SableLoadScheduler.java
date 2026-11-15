package me.cortex.voxy.commonImpl.compat.sable;

import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import me.cortex.voxy.common.util.ExceptionCleanup;

/** Server-thread admission and ownership; Sable/Minecraft calls live in the operations adapter. */
final class SableLoadScheduler {
    enum Type { HOLDING, TICKING, FULL }
    private static final Type[] TYPES = Type.values();

    interface Operations {
        boolean isChunkPresent(long chunk);
        void acquire(Type type, long chunk);
        void release(Type type, long chunk);
    }

    private final LongSet[] tracked;
    private final LongSet[] desired = {new LongOpenHashSet(), new LongOpenHashSet(), new LongOpenHashSet()};
    private final LongLinkedOpenHashSet[] pending = {
            new LongLinkedOpenHashSet(), new LongLinkedOpenHashSet(), new LongLinkedOpenHashSet()};
    private int nextType;
    private long admissionTick = Long.MIN_VALUE;
    private int admittedThisTick;

    SableLoadScheduler(LongSet ticking, LongSet full, LongSet holding) {
        this.tracked = new LongSet[]{holding, ticking, full};
    }

    void targets(LongSet ticking, LongSet full, LongSet holding) {
        this.desired[0] = holding;
        this.desired[1] = ticking;
        this.desired[2] = new LongOpenHashSet(full);
        this.desired[2].removeAll(ticking);
        for (int type = 0; type < 3; type++) {
            var iterator = this.pending[type].iterator();
            while (iterator.hasNext()) {
                long chunk = iterator.nextLong();
                if (!this.desired[type].contains(chunk) || this.tracked[type].contains(chunk)) iterator.remove();
            }
            // Retain existing order across moving/rebuilt plans; append only new work.
            for (long chunk : this.desired[type]) {
                if (!this.tracked[type].contains(chunk)) this.pending[type].add(chunk);
            }
        }
    }

    int apply(long tick, int budget, boolean allowNew, Operations operations) {
        if (tick != this.admissionTick) {
            this.admissionTick = tick;
            this.admittedThisTick = 0;
        }
        this.releaseStale(operations);
        if (!allowNew) return 0;
        int admitted = 0, exhausted = 0;
        while (this.admittedThisTick < budget && exhausted < 3) {
            int type = this.nextType;
            this.nextType = (type + 1) % 3;
            boolean requested = false;
            while (!this.pending[type].isEmpty()) {
                long chunk = this.pending[type].removeFirstLong();
                if (this.tracked[type].contains(chunk)) continue;
                if (type == 0 && operations.isChunkPresent(chunk)) continue;
                // Reserve ownership before a call that may apply its side effect and then throw.
                this.tracked[type].add(chunk);
                this.admittedThisTick++;
                operations.acquire(TYPES[type], chunk);
                if (type != 0) {
                    int other = 3 - type;
                    if (this.tracked[other].contains(chunk)) {
                        operations.release(TYPES[other], chunk);
                        this.tracked[other].remove(chunk);
                    }
                }
                admitted++;
                requested = true;
                break;
            }
            exhausted = requested ? 0 : exhausted + 1;
        }
        return admitted;
    }

    private void releaseStale(Operations operations) {
        var cleanup = new ExceptionCleanup(null);
        for (int type = 0; type < 3; type++) {
            var iterator = this.tracked[type].iterator();
            while (iterator.hasNext()) {
                long chunk = iterator.nextLong();
                if (this.desired[type].contains(chunk)) continue;
                if (type == 0) {
                    // Sable's native FULL chunk owner still needs its holding keep-loaded flag.
                    if (operations.isChunkPresent(chunk)) continue;
                } else {
                    int other = 3 - type;
                    if (this.desired[other].contains(chunk) && !this.tracked[other].contains(chunk)) continue;
                }
                Type ticketType = TYPES[type];
                cleanup.run(() -> {
                    operations.release(ticketType, chunk);
                    iterator.remove();
                });
            }
        }
        cleanup.rethrow();
    }

    boolean hasTicket(long chunk) { return this.tracked[1].contains(chunk) || this.tracked[2].contains(chunk); }

    void retryMissingHolding(LongSet loadedHolding) {
        var iterator = this.tracked[0].iterator();
        while (iterator.hasNext()) {
            long chunk = iterator.nextLong();
            if (this.desired[0].contains(chunk) && !loadedHolding.contains(chunk)) {
                iterator.remove();
                this.pending[0].add(chunk);
            }
        }
    }
}
