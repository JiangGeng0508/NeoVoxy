package me.cortex.voxy.common.world.service;

import it.unimi.dsi.fastutil.HashCommon;
import me.cortex.voxy.common.Logger;
import me.cortex.voxy.common.config.section.SectionStorage;
import me.cortex.voxy.common.voxelization.VoxelizedSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.other.Mipper;
import net.minecraft.core.Holder;
import net.minecraft.util.SimpleBitStorage;
import net.minecraft.util.ZeroBitStorage;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.GlobalPalette;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.MissingPaletteEntryException;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.ToIntFunction;
import java.util.zip.CRC32C;

/** A world's position-independent terrain conversions, before WorldUpdater applies neighbour-dependent changes. */
public final class VoxelizedSectionCache {
    // Bump when conversion, mip selection or the record format changes. Slots bound both RAM and disk.
    private static final String TABLE = "ingest_reuse_v1";
    private static final int SLOTS = 256;
    private final Slot[] slots = new Slot[SLOTS];
    private final SectionStorage storage;
    private volatile boolean persistent;
    private final LongAdder hits = new LongAdder();

    private static final class Slot {
        Entry entry;
        boolean probed, dirty;
    }

    private record Entry(byte[] inputs, int nonAir, long[] voxels) {
        void copyTo(VoxelizedSection destination) {
            destination.lvl0NonAirCount = this.nonAir;
            System.arraycopy(this.voxels, 0, destination.section, 0, this.voxels.length);
        }

        byte[] encode() {
            var record = ByteBuffer.allocate(this.inputs.length + 2 * Integer.BYTES + this.voxels.length * Long.BYTES);
            record.put(this.inputs).putInt(this.nonAir);
            record.asLongBuffer().put(this.voxels);
            record.putInt(record.capacity() - Integer.BYTES, checksum(record.array()));
            return record.array();
        }

        static Entry decode(byte[] record, byte[] inputs, int voxelCount) {
            if (record == null || record.length != inputs.length + 2 * Integer.BYTES + voxelCount * Long.BYTES
                    || !Arrays.equals(inputs, 0, inputs.length, record, 0, inputs.length)) return null;
            var bytes = ByteBuffer.wrap(record);
            if (bytes.getInt(record.length - Integer.BYTES) != checksum(record)) return null;
            int nonAir = bytes.position(inputs.length).getInt();
            if (nonAir < 0 || nonAir > 4096) return null;
            long[] voxels = new long[voxelCount];
            bytes.asLongBuffer().get(voxels);
            return new Entry(inputs, nonAir, voxels);
        }

        private static int checksum(byte[] record) {
            CRC32C crc = new CRC32C();
            crc.update(record, 0, record.length - Integer.BYTES);
            return (int) crc.getValue();
        }
    }

    public VoxelizedSectionCache(SectionStorage storage) {
        this.storage = storage;
        try { this.persistent = storage.supportsAuxTable(TABLE); }
        catch (RuntimeException error) { this.disablePersistence(error); }
        Arrays.setAll(this.slots, index -> new Slot());
    }

    public long hits() { return this.hits.sum(); }

    /** Encode packed inputs, using this store's mapper IDs so the same proof works after reopening it. */
    static byte[] inputs(Mapper mapper, LevelChunkSection section, DataLayer blockLight, DataLayer skyLight) {
        var states = section.getStates();
        if (states.getClass() != PalettedContainer.class || !(section.getBiomes() instanceof PalettedContainer<Holder<Biome>> biomes)
                || biomes.getClass() != PalettedContainer.class) return null;
        int stateBytes = paletteBytes(states), biomeBytes = paletteBytes(biomes);
        if (stateBytes < 0 || biomeBytes < 0) return null;
        var bytes = ByteBuffer.allocate(stateBytes + biomeBytes + lightBytes(blockLight) + lightBytes(skyLight));
        if (!putPalette(bytes, states, state -> {
            int id = mapper.getIdForBlockState(state);
            return (id << 7) | Mipper.blockMetadata(mapper, id);
        })) return null;
        if (!putPalette(bytes, biomes, biome -> biome.unwrapKey().isPresent() ? mapper.getIdForBiome(biome) : -1)) return null;
        putLight(bytes, blockLight);
        putLight(bytes, skyLight);
        return bytes.array();
    }

    private static int paletteBytes(PalettedContainer<?> container) {
        var data = container.data;
        // A global palette's numbering comes from the current registry. Use ordinary conversion there.
        if (data.palette() instanceof GlobalPalette<?> || data.palette().getSize() > 256
                || !(data.storage() instanceof SimpleBitStorage || data.storage() instanceof ZeroBitStorage)) return -1;
        return 3 * Integer.BYTES + data.palette().getSize() * Integer.BYTES + data.storage().getRaw().length * Long.BYTES;
    }

    private static <T> boolean putPalette(ByteBuffer into, PalettedContainer<T> container, ToIntFunction<T> id) {
        var data = container.data;
        var palette = data.palette();
        into.putInt(palette.getSize());
        for (int i = 0; i < palette.getSize(); i++) {
            T value;
            try { value = palette.valueFor(i); }
            catch (MissingPaletteEntryException missing) { return false; }
            if (value == null) return false;
            int mapped = id.applyAsInt(value);
            if (mapped < 0) return false;
            into.putInt(mapped);
        }
        long[] packed = data.storage().getRaw();
        into.putInt(data.storage().getBits()).putInt(packed.length);
        into.asLongBuffer().put(packed);
        into.position(into.position() + packed.length * Long.BYTES);
        return true;
    }

    private static int lightBytes(DataLayer light) {
        return 1 + (light == null || light.isDefinitelyHomogenous() ? 0 : light.getData().length);
    }

    private static void putLight(ByteBuffer into, DataLayer light) {
        if (light == null) into.put((byte) -1);
        else if (light.isDefinitelyHomogenous()) into.put((byte) light.get(0, 0, 0));
        else into.put((byte) -2).put(light.getData());
    }

    private static int index(byte[] inputs) { return HashCommon.mix(Arrays.hashCode(inputs)) & (SLOTS - 1); }

    boolean restore(byte[] inputs, VoxelizedSection into) {
        int index = index(inputs);
        Slot slot = this.slots[index];
        synchronized (slot) {
            if (!slot.probed && this.persistent) {
                slot.probed = true;
                try { slot.entry = Entry.decode(this.storage.getAux(TABLE, index), inputs, into.section.length); }
                catch (RuntimeException error) { this.disablePersistence(error); }
            }
            if (slot.entry == null || !Arrays.equals(slot.entry.inputs, inputs)) return false;
            slot.entry.copyTo(into);
        }
        this.hits.increment();
        return true;
    }

    void remember(byte[] inputs, VoxelizedSection result) {
        Slot slot = this.slots[index(inputs)];
        synchronized (slot) {
            // Once occupied, a miss reuses the slot's 37 KiB array. Worker scratch never escapes.
            long[] voxels = slot.entry == null ? new long[result.section.length] : slot.entry.voxels;
            System.arraycopy(result.section, 0, voxels, 0, voxels.length);
            slot.entry = new Entry(inputs, result.lvl0NonAirCount, voxels);
            slot.probed = true;
            slot.dirty = true;
        }
    }

    /** Called after the world's workers have released their references and before closing its store. */
    public void close() {
        for (int i = 0; i < this.slots.length; i++) {
            Slot slot = this.slots[i];
            if (slot.dirty && this.persistent) {
                try { this.storage.putAux(TABLE, i, slot.entry.encode()); }
                catch (RuntimeException error) { this.disablePersistence(error); }
            }
            slot.entry = null;
            slot.dirty = false;
        }
    }

    private void disablePersistence(RuntimeException error) {
        this.persistent = false;
        Logger.warn("Could not access persisted ingest reuse data", error);
    }
}
