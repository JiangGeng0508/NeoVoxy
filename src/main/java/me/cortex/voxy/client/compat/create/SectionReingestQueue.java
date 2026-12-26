package me.cortex.voxy.client.compat.create;

import me.cortex.voxy.client.ClientSectionIngest;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.world.phys.AABB;

public final class SectionReingestQueue {
    private SectionReingestQueue() {}

    private static final int SECTIONS_PER_TICK = 16;

    private record Pending(long sectionPos, long fireTick) {}

    private static final java.util.ArrayDeque<Pending> QUEUE = new java.util.ArrayDeque<>();
    private static final it.unimi.dsi.fastutil.longs.LongOpenHashSet QUEUED =
            new it.unimi.dsi.fastutil.longs.LongOpenHashSet();
    private static long clientTick;
    private static WorldIdentifier scheduledWorld;

    public static void scheduleBox(ClientLevel level, AABB box, int delayTicks) {
        var world = WorldIdentifier.of(level);
        if (world == null) return;
        if (scheduledWorld != world) {
            clear();
            scheduledWorld = world;
        }
        int minX = SectionPos.blockToSectionCoord((int) Math.floor(box.minX));
        int maxX = SectionPos.blockToSectionCoord((int) Math.floor(box.maxX));
        int minY = Math.max(level.getMinSection(), SectionPos.blockToSectionCoord((int) Math.floor(box.minY)));
        int maxY = Math.min(level.getMaxSection() - 1, SectionPos.blockToSectionCoord((int) Math.floor(box.maxY)));
        int minZ = SectionPos.blockToSectionCoord((int) Math.floor(box.minZ));
        int maxZ = SectionPos.blockToSectionCoord((int) Math.floor(box.maxZ));
        long fire = clientTick + delayTicks;
        for (int sx = minX; sx <= maxX; sx++) {
            for (int sy = minY; sy <= maxY; sy++) {
                for (int sz = minZ; sz <= maxZ; sz++) {
                    long key = SectionPos.asLong(sx, sy, sz);
                    if (QUEUED.add(key)) {
                        QUEUE.addLast(new Pending(key, fire));
                    }
                }
            }
        }
    }

    public static void tick(Minecraft mc) {
        clientTick++;
        var level = mc.level;
        if (level == null || scheduledWorld != WorldIdentifier.of(level)) {
            if (!QUEUE.isEmpty()) {
                clear();
            }
            return;
        }
        int done = 0;
        while (done < SECTIONS_PER_TICK) {
            Pending head = QUEUE.peekFirst();
            if (head == null || head.fireTick() > clientTick) {
                return;
            }
            QUEUE.pollFirst();
            QUEUED.remove(head.sectionPos());
            done++;
            ClientSectionIngest.submit(level, SectionPos.of(head.sectionPos()));
        }
    }

    public static void clear() {
        scheduledWorld = null;
        QUEUE.clear();
        QUEUED.clear();
    }
}


