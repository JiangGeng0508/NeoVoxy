package me.cortex.voxy.common.world.service;

import me.cortex.voxy.common.config.section.SectionSerializationStorage;
import me.cortex.voxy.common.config.storage.inmemory.MemoryStorageBackend;
import me.cortex.voxy.common.config.storage.rocksdb.RocksDBStorageBackend;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.WorldEngine;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class VoxelizedSectionCacheTest {
    @TempDir Path directory;

    private VoxelIngestServiceTest.Fixture open() {
        var storage = new SectionSerializationStorage(new RocksDBStorageBackend(directory.toString()));
        return new VoxelIngestServiceTest.Fixture(storage, true, section -> {}, 1 << 20, 10);
    }

    private static void ingest(VoxelIngestServiceTest.Fixture f, LevelChunkSection section, int x, int y, int z,
                               DataLayer block, DataLayer sky) {
        var results = new ArrayList<Boolean>();
        assertTrue(f.service.rawIngest0(f.world, null, section, x, y, z, block, sky, VoxelIngestServiceTest.batch(results)));
        assertEquals(0, f.pool.tryRunAJob());
        assertEquals(List.of(true), results);
    }

    private static long[] readLevels(WorldEngine world, int x, int y, int z) {
        var values = VoxelizedSection.createEmpty().section;
        int i = 0;
        for (int level = 0; level <= WorldEngine.MAX_LOD_LAYER; level++) {
            int shift = level + 1, size = 16 >> level, mask = (1 << shift) - 1;
            var section = world.acquireIfExists(level, x >> shift, y >> shift, z >> shift);
            assertNotNull(section);
            try {
                assertNotEquals(0, section.getNonEmptyChildren(), "the renderer can descend to this terrain");
                for (int dy = 0; dy < size; dy++) for (int dz = 0; dz < size; dz++) for (int dx = 0; dx < size; dx++) {
                    values[i++] = section.get(WorldSection.getIndex((x & mask) * size + dx,
                            (y & mask) * size + dy, (z & mask) * size + dz));
                }
            } finally { section.release(); }
        }
        assertEquals(values.length, i);
        return values;
    }

    @Test void replaysAllFiveLevelsAtOtherCoordinatesAndAfterDatabaseReopen() {
        var source = IngestSnapshotTest.section(Blocks.STONE.defaultBlockState());
        source.setBlockState(3, 7, 1, Blocks.GOLD_BLOCK.defaultBlockState());
        var block = VoxelIngestServiceTest.light();
        var sky = new DataLayer(13);
        long[] expected;
        try (var f = open()) {
            ingest(f, source, -11, -3, 7, block, sky);
            expected = readLevels(f.world, -11, -3, 7);
            assertEquals(0, f.world.ingestCache.hits());
            ingest(f, source, 7, -3, -10, block, sky);
            assertEquals(1, f.world.ingestCache.hits());
            assertArrayEquals(expected, readLevels(f.world, 7, -3, -10));
        }
        try (var f = open()) {
            ingest(f, source, -29, -3, 24, block, sky);
            assertEquals(1, f.world.ingestCache.hits());
            assertArrayEquals(expected, readLevels(f.world, -29, -3, 24));
        }
    }

    @Test void changesToPackedStatesBiomesOrEitherLightRebuildAtTheDestination() {
        var source = IngestSnapshotTest.section(Blocks.STONE.defaultBlockState());
        var block = VoxelIngestServiceTest.light();
        var sky = new DataLayer(15);
        try (var f = open()) {
            ingest(f, source, 0, 0, 0, block, sky);
            source.setBlockState(0, 0, 0, Blocks.GOLD_BLOCK.defaultBlockState());
            ingest(f, source, 0, 0, 0, block, sky);
            assertSame(Blocks.GOLD_BLOCK.defaultBlockState(), f.read(0));
            ((PalettedContainer<Holder<Biome>>) source.getBiomes()).set(0, 0, 0, IngestSnapshotTest.DESERT);
            ingest(f, source, 0, 0, 0, block, sky);
            long value = readLevels(f.world, 0, 0, 0)[0];
            assertEquals(f.world.getMapper().getIdForBiome(IngestSnapshotTest.DESERT), Mapper.getBiomeId(value));
            sky = new DataLayer(5);
            ingest(f, source, 0, 0, 0, block, sky);
            assertEquals(0x75, Mapper.getLightId(readLevels(f.world, 0, 0, 0)[0]));
            block.set(0, 0, 0, 9);
            ingest(f, source, 0, 0, 0, block, sky);
            assertEquals(0x95, Mapper.getLightId(readLevels(f.world, 0, 0, 0)[0]));
            assertEquals(0, f.world.ingestCache.hits());
        }
    }

    @Test void hashCollisionsAreMissesAndWorkerScratchCannotModifySavedVoxels() {
        var storage = new SectionSerializationStorage(new MemoryStorageBackend());
        try {
            var cache = new VoxelizedSectionCache(storage);
            byte[] first = {0, 31}, second = {1, 0};
            assertEquals(Arrays.hashCode(first), Arrays.hashCode(second));
            var scratch = VoxelizedSection.createEmpty().setPosition(3, -1, 2).uniformAir(42);
            cache.remember(first, scratch);
            scratch.zero();
            assertFalse(cache.restore(second, scratch));
            assertTrue(cache.restore(first, scratch));
            assertEquals(42L, scratch.get(4, 0, 0, 0));
            assertEquals(3, scratch.x);
        } finally { storage.close(); }
    }

    @Test void damagedPersistentEntryFallsBackToFreshConversion() {
        var source = VoxelIngestServiceTest.stone();
        try (var f = open()) {
            ingest(f, source, 0, 0, 0, null, null);
        }
        var backend = new RocksDBStorageBackend(directory.toString());
        try {
            var keys = new ArrayList<Long>();
            String table = "ingest_reuse_v1";
            backend.forEachAux(table, (key, data) -> keys.add(key));
            assertEquals(1, keys.size());
            long key = keys.getFirst();
            var record = backend.getAux(table, key);
            record[record.length - 5] ^= 1;
            backend.putAux(table, key, record);
        } finally { backend.close(); }
        try (var f = open()) {
            ingest(f, source, -18, 0, 0, null, null);
            assertEquals(0, f.world.ingestCache.hits());
            assertSame(Blocks.STONE.defaultBlockState(), f.read(-18));
        }
    }
}
