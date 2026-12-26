package me.cortex.voxy.client;

import it.unimi.dsi.fastutil.shorts.ShortSet;
import me.cortex.voxy.client.compat.create.SectionReingestQueue;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.common.world.WorldSection;
import me.cortex.voxy.common.world.other.Mapper;
import me.cortex.voxy.common.world.service.VoxelIngestService;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.WorldIdentifier;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.ClientTickEvent;

/** Only compiled by client-section-retry.gradle. All mutations are confined to the disposable client. */
@EventBusSubscriber(modid = "voxy", value = Dist.CLIENT)
public final class ClientSectionRetryCheck {
    private static int ticks, loaded;
    private static SectionPos[] positions;
    private static boolean finished;

    @SubscribeEvent
    public static void onTick(ClientTickEvent.Post event) throws Exception {
        if (finished) return;
        if (++ticks > 3600) throw new AssertionError("Client section retry timeout");
        var mc = Minecraft.getInstance();
        var level = mc.level;
        if (level == null || mc.player == null || ++loaded < 100) return;
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance client)) return;
        var service = client.getIngestService();
        if (service.getTaskCount() != 0 || client.sectionIngest.pendingCount() != 0
                || client.sectionIngest.pendingColumns() != 0) return;
        if (positions == null) {
            var center = mc.player.chunkPosition();
            int x = center.x, y = level.getMaxSection() - 2, z = center.z;
            var targets = new SectionPos[]{SectionPos.of(x, y, z), SectionPos.of(x + 1, y, z),
                    SectionPos.of(x, y, z + 1), SectionPos.of(x - 1, y, z)};
            for (var pos : targets) if (section(level, pos) == null) return;
            positions = targets;
            exercise(mc, level, client, center);
            return;
        }

        var engine = WorldIdentifier.ofEngine(level);
        for (var pos : positions) {
            var section = engine.acquire(0, pos.x() >> 1, pos.y() >> 1, pos.z() >> 1);
            try {
                int index = WorldSection.getIndex((pos.x() & 1) * 16, (pos.y() & 1) * 16, (pos.z() & 1) * 16);
                var state = engine.getMapper().getBlockStateFromBlockId(Mapper.getBlockId(section.get(index)));
                check(state.is(Blocks.GOLD_BLOCK), "lost latest state at " + pos + " got " + state);
            } finally { section.release(); }
        }
        var stats = service.getStats();
        check(stats.arrayBytes() == 0 && stats.compatibilityBytes() == 0 && stats.keys() == 0, "backlog did not drain");
        System.out.println("CLIENT_SECTION_RETRY_PASS gold=4 pending=0 " + stats);
        finished = true;
        ClientColumnRetryCheck.run(level, client, positions[0].chunk());
        mc.stop();
    }

    private static void exercise(Minecraft mc, ClientLevel level, VoxyClientInstance client, ChunkPos center) throws Exception {
        var cache = level.getChunkSource();
        cache.updateViewRadius(6);
        var engine = WorldIdentifier.ofEngine(level);
        var service = client.getIngestService();
        var air = new LevelChunkSection(level.registryAccess().registryOrThrow(Registries.BIOME));
        // Hold the real queue monitor for one producer burst. Workers cannot take tasks until
        // the burst ends. Do not change its counters, thresholds, service permits or thread count.
        var field = VoxelIngestService.class.getDeclaredField("ingestQueue");
        field.setAccessible(true);
        synchronized (field.get(service)) {
            var before = service.getStats();
            check(before.queued() + before.running() == 0, "expected the initial world load to have drained");
            for (int i = 0; i < before.taskTarget(); i++) {
                check(VoxelIngestService.rawIngest(engine, null, air,
                        20000 + ((i >> 4) & 31), (i & 15) - 4, 20000 + (i >> 9), null, null), "filler refused");
            }
            ClientSectionIngest.submit(level, positions[0]);
            check(client.sectionIngest.pendingCount() == 1, "expected initial refusal");
            try {
                VoxyConfig.CONFIG.ingestEnabled = false;
                ClientSectionIngest.tick(null);
                check(client.sectionIngest.pendingCount() == 0, "disabled queue leaked a key");
            } finally {
                VoxyConfig.CONFIG.ingestEnabled = true;
            }
            for (int i = 0; i < 50; i++) {
                level.setBlocksDirty(positions[0].origin(), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState());
            }
            var packet = new ClientboundSectionBlocksUpdatePacket(positions[1], ShortSet.of((short) 0), air);
            mc.getConnection().handleChunkBlocksUpdate(packet);
            ClientSectionIngest.submit(level, positions[2]);
            SectionReingestQueue.scheduleBox(level, new AABB(positions[3].origin()), 2);
            SectionReingestQueue.tick(mc);
            check(client.sectionIngest.pendingCount() == 3, "Create delay did not hold");
            SectionReingestQueue.tick(mc);
            check(client.sectionIngest.pendingCount() == 4, "block/packet keys missing or duplicated");
            var full = service.getStats();
            check(full.refused() == before.refused() + 2 && full.overTarget() == before.overTarget()
                    && full.queued() == before.taskTarget(), "invalid admission " + full);
            // No new event accompanies the mutation. Only a fresh read can observe these values.
            for (var pos : positions) section(level, pos).setBlockState(0, 0, 0, Blocks.GOLD_BLOCK.defaultBlockState());
            cache.drop(positions[2].chunk());
            check(client.sectionIngest.pendingCount() == 3, "drop did not capture the outgoing section");
            cache.updateViewCenter(center.x + 5, center.z);
            cache.updateViewRadius(2);
            cache.updateViewCenter(center.x, center.z);
            check(client.sectionIngest.pendingCount() == 2 && section(level, positions[3]) == null, "resize evictions");
            check(service.getStats().overTarget() >= before.overTarget() + 2, "final captures must not be refused");
            System.out.println("CLIENT_SECTION_RETRY_PRESSURE pending=2 " + service.getStats());
        }
    }

    private static LevelChunkSection section(ClientLevel level, SectionPos pos) {
        var chunk = level.getChunkSource().getChunk(pos.x(), pos.z(), ChunkStatus.FULL, false);
        return chunk == null ? null : chunk.getSection(level.getSectionIndexFromSectionY(pos.y()));
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
