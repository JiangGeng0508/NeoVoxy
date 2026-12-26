package me.cortex.voxy.common.world;

import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.commonImpl.VoxyCommon;

import static me.cortex.voxy.common.world.WorldEngine.*;

public class WorldUpdater {

    /** 将一个底层体素区写入存储，并把必要的变化向上冒泡到所有 LOD 层。 */
    public static void insertUpdate(WorldEngine into, VoxelizedSection section) {
        // Mine in Abyss 的世界坐标需要先映射到有限的存储范围。
        if (VoxyCommon.IS_MINE_IN_ABYSS) {
            int sector = (section.x+512)>>10;
            section.setPosition(section.x-(sector<<10), section.y+16+(256-32-sector*30), section.z);//Note sector size mult is 30 because the top chunk is replicated (and so is bottom chunk)
        }

        if (!into.isLive) throw new IllegalStateException("World is not live");
        WorldSection current = null;
        try {
            for (int lvl = 0; lvl <= MAX_LOD_LAYER; lvl++) {
                var child = current;
                // Until acquire succeeds, the outer finally still owns the child.
                current = into.acquire(lvl, section.x >> (lvl + 1), section.y >> (lvl + 1), section.z >> (lvl + 1));
                try {
                    updateLevel(into, section, current, child);
                } finally {
                    if (child != null) child.release();
                }
            }
        } finally {
            if (current != null) current.release();
        }
    }

    private static void updateLevel(WorldEngine into, VoxelizedSection section, WorldSection current, WorldSection child) {
        var below = acquireBelowIfNeeded(into, section, current);
        try {
            InsertResult update;
            boolean coverageChanged;
            boolean childrenChanged;
            synchronized (current) {
                update = insertSectionLvlIntoWorld(below, section, current);
                coverageChanged = current.markKnownOctant(section.x, section.y, section.z);
                if (child == null) {
                    int delta = section.lvl0NonAirCount - update.previousNonAirCount();
                    if (delta != 0) current.addNonEmptyBlockCount(delta);
                    childrenChanged = delta != 0 && current.updateLvl0State();
                } else {
                    // A failed parent load can leave an already-saved child unchanged on retry.
                    childrenChanged = current.updateEmptyChildState(child) != 0;
                }
            }

            // Callbacks and final releases can trigger serialization. Keep both outside voxel locks.
            try {
                if (update.belowChanged()) into.markDirty(below, UPDATE_TYPE_BLOCK_BIT, 1 << 1);
            } finally {
                // A failing neighbor callback must not lose this section's changes.
                int flags = (update.changed() || coverageChanged ? UPDATE_TYPE_BLOCK_BIT : 0)
                        | (childrenChanged ? UPDATE_TYPE_CHILD_EXISTENCE_BIT : 0);
                if (flags != 0) {
                    into.markDirty(current, flags, update.changed() ? neighborMask(section, current.lvl) : 0);
                }
            }
        } finally {
            if (below != null) below.release();
        }
    }

    // Only carriers on the bottom face can reach another section. Resolve that
    // dependency before modifying any voxels, so a cold read can fail cleanly.
    private static WorldSection acquireBelowIfNeeded(WorldEngine into, VoxelizedSection section, WorldSection current) {
        int level = current.lvl;
        if (level == 0 || (section.y & ((1 << (level + 1)) - 1)) != 0) return null;
        int base = VoxelizedSection.getBaseIndexForLevel(level);
        int size = 16 >> level;
        for (int i = base; i < base + size * size; i++) {
            if (Mapper.isSurfaceCarrier(section.section[i])) {
                return into.acquire(level, current.x, current.y - 1, current.z);
            }
        }
        return null;
    }

    private static int neighborMask(VoxelizedSection section, int level) {
        int shift = level + 1;
        int neighbors = 0;
        neighbors |= ((section.y ^ (section.y - 1)) >> shift) == 0 ? 0 : 1 << 0;
        neighbors |= ((section.y ^ (section.y + 1)) >> shift) == 0 ? 0 : 1 << 1;
        neighbors |= ((section.x ^ (section.x - 1)) >> shift) == 0 ? 0 : 1 << 2;
        neighbors |= ((section.x ^ (section.x + 1)) >> shift) == 0 ? 0 : 1 << 3;
        neighbors |= ((section.z ^ (section.z - 1)) >> shift) == 0 ? 0 : 1 << 4;
        neighbors |= ((section.z ^ (section.z + 1)) >> shift) == 0 ? 0 : 1 << 5;
        return neighbors;
    }

    private record InsertResult(boolean changed, int previousNonAirCount, boolean belowChanged) {}

    /** 更新单个 LOD 层。调用方持有当前区段锁，并负责在锁外释放借用的下方区段。 */
    private static InsertResult insertSectionLvlIntoWorld(WorldSection belowWorldSection, VoxelizedSection section, WorldSection worldSection) {
        final long[] vdat = section.section;
        final int lvl = worldSection.lvl;

        final int msk = (1<<(lvl+1))-1;
        final int bx = (section.x&msk)<<(4-lvl);
        final int by = (section.y&msk)<<(4-lvl);
        final int bz = (section.z&msk)<<(4-lvl);

        int nonAirCount = 0;
        boolean didStateChange = false;
        boolean belowDidStateChange = false;

        // 均匀块无需物化整段数组，避免无意义的写入和缓存抖动。
        {
            long[] existing = worldSection._rawOrNull();
            if (existing == null) {
                long uniform = worldSection.getUniformValue();
                boolean allSame = true;
                if (lvl == 0) {
                    for (int i = 0; i <= 0xFFF; i++) {
                        if (vdat[i] != uniform) { allSame = false; break; }
                    }
                } else {
                    int baseVIdx = VoxelizedSection.getBaseIndexForLevel(lvl);
                    for (int i = baseVIdx; i <= (0xFFF >> (lvl * 3)) + baseVIdx; i++) {
                        if (Mapper.isSurfaceCarrier(vdat[i]) || vdat[i] != uniform) { allSame = false; break; }
                    }
                }
                if (allSame) {
                    me.cortex.voxy.commonImpl.PerfStats.sectionUniformWriteSkipped.increment();
                    return new InsertResult(false, lvl == 0 && !Mapper.isAir(uniform) ? 4096 : 0, false);
                }
            }
        }

        // 按 WorldSection 的 Morton/平面布局写入，保持底层数组顺序不变。
        {
            var secD = worldSection.materialize();
            int baseSec = bx | (bz << 5) | (by << 10);
            if (lvl == 0) {
                final int secMsk = 0b1100|(0xf << 5) | (0xf << 10);
                final int iSecMsk1 = (~secMsk) + 1;

                int secIdx = 0;

                // i.e. instead of doing 4 consecutive blocks, which would all be in the same cache line
                // do 4 seperate rows so they are in different cache lines, should allow
                // more instruction pipelining (in theory)
                for (int i = 0; i <= 0xFFF; i+=4) {
                    int cSecIdx = secIdx + baseSec;
                    secIdx = (secIdx + iSecMsk1) & secMsk;

                    long oldId0 = secD[cSecIdx+0]; secD[cSecIdx+0] = vdat[i+0];
                    long oldId1 = secD[cSecIdx+1]; secD[cSecIdx+1] = vdat[i+1];
                    long oldId2 = secD[cSecIdx+2]; secD[cSecIdx+2] = vdat[i+2];
                    long oldId3 = secD[cSecIdx+3]; secD[cSecIdx+3] = vdat[i+3];

                    nonAirCount += Mapper.isNotAirInt(oldId0); didStateChange |= vdat[i+0] != oldId0;
                    nonAirCount += Mapper.isNotAirInt(oldId1); didStateChange |= vdat[i+1] != oldId1;
                    nonAirCount += Mapper.isNotAirInt(oldId2); didStateChange |= vdat[i+2] != oldId2;
                    nonAirCount += Mapper.isNotAirInt(oldId3); didStateChange |= vdat[i+3] != oldId3;
                }
            } else {
                int baseVIdx = VoxelizedSection.getBaseIndexForLevel(lvl);

                int secMsk = 0xF >> lvl;
                secMsk |= (secMsk << 5) | (secMsk << 10);
                int iSecMsk1 = (~secMsk) + 1;

                int secIdx = 0;
                for (int i = baseVIdx; i <= (0xFFF >> (lvl * 3)) + baseVIdx; i++) {
                    int cSecIdx = secIdx + baseSec;
                    secIdx = (secIdx + iSecMsk1) & secMsk;
                    long newId = vdat[i];
                    if (Mapper.isSurfaceCarrier(newId)) {
                        if (((cSecIdx >> 10) & 31) != 0 && !Mapper.isAir(secD[cSecIdx - (1 << 10)])) {
                            int belowIndex = cSecIdx - (1 << 10);
                            long below = Mapper.applySurfaceCarrier(secD[belowIndex], newId);
                            didStateChange |= below != secD[belowIndex];
                            secD[belowIndex] = below;
                            newId = Mapper.clearSurfaceCarrier(newId);
                        } else if (((cSecIdx >> 10) & 31) == 0) {
                            int belowIndex = (31 << 10) | (cSecIdx & 0x3FF);
                            // Nested section locks always descend in Y. Readers take
                            // one section at a time, including the map snapshot worker.
                            synchronized (belowWorldSection) {
                                long oldBelow = belowWorldSection.get(belowIndex);
                                if (!Mapper.isAir(oldBelow)) {
                                    long below = Mapper.applySurfaceCarrier(oldBelow, newId);
                                    if (below != oldBelow) {
                                        belowWorldSection.materialize()[belowIndex] = below;
                                        belowDidStateChange = true;
                                    }
                                    newId = Mapper.clearSurfaceCarrier(newId);
                                } else {
                                    newId = Mapper.restoreSurfaceCarrier(newId);
                                }
                            }
                        } else {
                            newId = Mapper.restoreSurfaceCarrier(newId);
                        }
                    }
                    long oldId = secD[cSecIdx];
                    didStateChange |= newId != oldId;
                    secD[cSecIdx] = newId;
                }
            }
        }

        return new InsertResult(didStateChange, nonAirCount, belowDidStateChange);
    }
}
