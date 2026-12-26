package me.cortex.voxy.common.world.other;

import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.voxelization.WorldVoxilizedSectionMipper;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.WorldUpdater;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

/** Regression cases adapted from neo-voxy-multiversion's TerrainMipperVerification. */
class MipperTest {
    private static final long AIR = Mapper.airWithLight(0x0F);
    private MemoryStorageBackend storage;
    private Mapper mapper;
    private long stone, grass, water;

    @BeforeEach
    void createMapper() {
        this.storage = new MemoryStorageBackend();
        this.mapper = new Mapper(this.storage);
        this.stone = Mapper.composeMappingId((byte) 0x0F,
                this.mapper.getIdForBlockState(Blocks.STONE.defaultBlockState()), 2);
        this.grass = Mapper.composeMappingId((byte) 0x0F,
                this.mapper.getIdForBlockState(Blocks.GRASS_BLOCK.defaultBlockState()), 3);
        this.water = Mapper.composeMappingId((byte) 0x0F,
                this.mapper.getIdForBlockState(Blocks.WATER.defaultBlockState()), 4);
    }

    @AfterEach
    void closeMapper() {
        this.mapper.close();
        this.storage.close();
    }

    @Test
    void preservesIdenticalVoxelsAfterRestoringPendingSurfaces() {
        long litStone = Mapper.withLight(this.stone, 0xA3);
        long[] children = new long[8];
        for (long voxel : new long[]{Mapper.airWithLight(0xAF), litStone, this.water}) {
            Arrays.fill(children, voxel);
            assertEquals(voxel, mip(children));
        }

        Arrays.fill(children, Mapper.makeSurfaceCarrier(litStone));
        assertEquals(litStone, mip(children));
    }

    @Test
    void equalBlockIdsStillRespectDifferencesInBiomeAndLight() {
        long upperBiome = Mapper.withBlockBiome(this.stone, Mapper.getBlockId(this.stone), 5);
        assertEquals(upperBiome, mip(this.stone, this.stone, this.stone, this.stone,
                upperBiome, this.stone, this.stone, this.stone));

        long darkAir = Mapper.airWithLight(0xA0);
        assertEquals(Mapper.airWithLight(0x2F), mip(darkAir, darkAir, AIR, AIR, AIR, AIR, AIR, AIR));
    }

    @Test
    void preservesEveryHalfOccupiedArrangementWithoutFillingMinoritySolids() {
        for (int mask = 0; mask < 256; mask++) {
            long[] children = new long[8];
            for (int i = 0; i < children.length; i++) {
                children[i] = (mask & (1 << i)) != 0 ? this.stone : AIR;
            }
            long parent = mip(children);
            assertEquals(Integer.bitCount(mask) >= 4,
                    !Mapper.isAir(parent) || Mapper.isSurfaceCarrier(parent), "occupancy mask=" + mask);
        }
    }

    @Test
    void retainsOneBlockWallsAndRoofsThroughAllFourMipLevels() {
        for (int axis = 0; axis < 3; axis++) {
            for (int position = 0; position < 16; position++) {
                var section = VoxelizedSection.createEmpty();
                Arrays.fill(section.section, AIR);
                for (int y = 0; y < 16; y++) for (int z = 0; z < 16; z++) for (int x = 0; x < 16; x++) {
                    if ((axis == 0 ? x : axis == 1 ? y : z) == position) {
                        section.section[y * 256 + z * 16 + x] = this.stone;
                    }
                }
                WorldVoxilizedSectionMipper.mipSection(section, this.mapper);
                for (int level = 1; level <= 4; level++) {
                    int size = 16 >> level;
                    int occupied = 0;
                    for (int y = 0; y < size; y++) for (int z = 0; z < size; z++) for (int x = 0; x < size; x++) {
                        long voxel = section.get(level, x, y, z);
                        if (!Mapper.isAir(voxel) || Mapper.isSurfaceCarrier(voxel)) occupied++;
                    }
                    assertEquals(size * size, occupied,
                            "thin plane axis=" + axis + ", pos=" + position + ", level=" + level);
                }
            }
        }
    }

    @Test
    void preservesGroundHeightAndSurfaceMaterialWhenWritingMips() throws ReflectiveOperationException {
        var insert = WorldUpdater.class.getDeclaredMethod("insertSectionLvlIntoWorld",
                WorldSection.class, VoxelizedSection.class, WorldSection.class);
        insert.setAccessible(true);
        // Check the actual write: unresolved boundary surfaces must land on the supporting
        // voxel below, rather than raising the terrain or persisting a transient carrier.
        for (int height = 1; height < 16; height++) {
            var section = VoxelizedSection.createEmpty();
            Arrays.fill(section.section, AIR);
            for (int y = 0; y < height; y++) {
                Arrays.fill(section.section, y * 256, (y + 1) * 256,
                        y == height - 1 ? this.grass : this.stone);
            }
            WorldVoxilizedSectionMipper.mipSection(section, this.mapper);
            for (int sectionY : new int[]{1, -1, 1201}) {
                section.setPosition(0, sectionY, 0);
                for (int level = 1; level <= 4; level++) {
                    int scale = 1 << level;
                    int size = 16 >> level;
                    var target = WorldSection._createRawUntrackedUnsafeSection(
                            level, 0, sectionY >> (level + 1), 0);
                    int baseY = (sectionY & ((1 << (level + 1)) - 1)) << (4 - level);
                    long[] data = target.materialize();
                    Arrays.fill(data, AIR);
                    Arrays.fill(data, 0, baseY * 1024, this.stone);
                    insert.invoke(null, null, section, target);

                    int top = baseY;
                    for (int y = baseY; y < baseY + size; y++) {
                        if (!Mapper.isAir(target.get(WorldSection.getIndex(0, y, 0)))) top = y + 1;
                    }
                    String context = "height=" + height + ", sectionY=" + sectionY + ", level=" + level;
                    assertEquals(sectionY * 16 + (height / scale) * scale,
                            (target.y * 32 + top) * scale, context);
                    long surface = target.get(WorldSection.getIndex(0, top - 1, 0));
                    assertEquals(Mapper.getBlockId(this.grass), Mapper.getBlockId(surface), context);
                    assertEquals(Mapper.getBiomeId(this.grass), Mapper.getBiomeId(surface), context);
                    for (int y = 0; y < baseY + size; y++) {
                        assertFalse(Mapper.isSurfaceCarrier(target.get(WorldSection.getIndex(0, y, 0))), context);
                    }
                    var result = insert.invoke(null, null, section, target);
                    var changed = result.getClass().getDeclaredMethod("changed");
                    changed.setAccessible(true);
                    assertFalse((boolean) changed.invoke(result), "repeated terrain write must be stable: " + context);
                }
            }
        }
    }

    @Test
    void boundaryCarrierReleasesBothSectionsOnReadAndCallbackFailures() {
        var storage = new SectionSerializationStorage(new MemoryStorageBackend()) {
            boolean fail = true;
            @Override public int loadSection(WorldSection section) {
                if (fail && section.y == -1) {
                    fail = false;
                    throw new IllegalStateException("injected neighbor read failure");
                }
                return super.loadSection(section);
            }
        };
        var engine = new WorldEngine(storage);
        engine.setSaveCallback((world, section, nonBlocking, acquired) -> {
            assertFalse(Thread.holdsLock(section));
            storage.saveSection(section);
            section.setNotDirty();
            return false;
        });
        try {
            var support = WorldSection._createRawUntrackedUnsafeSection(1, 0, -1, 0);
            support.setUniform(this.stone);
            storage.saveSection(support);
            var input = VoxelizedSection.createEmpty().uniformAir(AIR);
            input.section[0] = this.stone;
            input.lvl0NonAirCount = 1;
            int base = VoxelizedSection.getBaseIndexForLevel(1);
            input.section[base] = this.stone;
            input.section[base + 1] = Mapper.makeSurfaceCarrier(this.grass);

            var read = assertThrows(IllegalStateException.class, () -> WorldUpdater.insertUpdate(engine, input));
            assertEquals("injected neighbor read failure", read.getMessage());
            assertFalse(engine.isWorldUsed());
            var parent = engine.acquire(1, 0, 0, 0);
            try {
                assertTrue(Mapper.isAir(parent.get(0)), "failed read must precede any writes to this layer");
                assertEquals(0, parent.getNonEmptyChildren());
            } finally { parent.release(); }

            var failure = new IllegalStateException("injected neighbor callback failure");
            engine.setDirtyCallback((section, flags, neighbors) -> {
                assertFalse(Thread.holdsLock(section));
                if (section.y == -1) throw failure;
            });
            assertSame(failure, assertThrows(IllegalStateException.class, () -> WorldUpdater.insertUpdate(engine, input)));
            assertFalse(engine.isWorldUsed());
            var saved = WorldSection._createRawUntrackedUnsafeSection(1, 0, 0, 0);
            assertEquals(0, storage.loadSection(saved));
            assertEquals(this.stone, saved.get(0));
            assertEquals(1, saved.getNonEmptyChildren());
            assertEquals(0, storage.loadSection(support));
            assertEquals(this.grass, support.get(WorldSection.getIndex(1, 31, 0)));

            engine.setDirtyCallback(null);
            WorldUpdater.insertUpdate(engine, input);
            assertFalse(engine.isWorldUsed());
        } finally { engine.free(); }
    }

    @Test
    void preservesFluidRulesAndLightAcrossPendingSurfaceMips() {
        assertEquals(Mapper.getBlockId(this.water), Mapper.getBlockId(mip(
                this.water, this.water, this.water, this.water, AIR, AIR, AIR, AIR)));
        assertEquals(Mapper.getBlockId(this.stone), Mapper.getBlockId(mip(
                this.water, this.water, this.water, this.water, this.stone, this.stone, this.stone, this.stone)));
        assertTrue(Mapper.isAir(mip(this.water, AIR, AIR, AIR, AIR, AIR, AIR, AIR)));

        long litStone = Mapper.withLight(this.stone, 0xA3);
        long carrier = mip(litStone, litStone, litStone, litStone, AIR, AIR, AIR, AIR);
        assertTrue(Mapper.isSurfaceCarrier(carrier));
        assertEquals(0x5F, Mapper.getLightId(carrier));
        long parent = mip(carrier, carrier, carrier, carrier, AIR, AIR, AIR, AIR);
        assertTrue(Mapper.isSurfaceCarrier(parent));
        assertEquals(Mapper.getBlockId(this.stone), Mapper.getBlockId(Mapper.restoreSurfaceCarrier(parent)));
        assertEquals(0x2F, Mapper.getLightId(parent));
    }

    private long mip(long... children) {
        return Mipper.mip(children[0], children[1], children[2], children[3],
                children[4], children[5], children[6], children[7], this.mapper);
    }
}
