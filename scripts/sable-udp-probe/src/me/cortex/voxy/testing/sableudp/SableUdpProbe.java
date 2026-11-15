package me.cortex.voxy.testing.sableudp;

import com.google.gson.GsonBuilder;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.ticket.SubLevelLoadingTicketType;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Unit;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;

@Mod("sable_udp_probe")
@EventBusSubscriber(modid = "sable_udp_probe", value = Dist.CLIENT)
public final class SableUdpProbe {
    private static int ticks, rounds;
    private static boolean finished;
    private static ServerSubLevel ship;
    private static final List<Long> forcedParents = new ArrayList<>();

    @SubscribeEvent public static void clientTick(ClientTickEvent.Post event) { SnapshotFaults.captureStats(); }

    @SubscribeEvent public static void tick(ServerTickEvent.Post event) throws Exception {
        if (finished || event.getServer().getPlayerList().getPlayers().isEmpty()) return;
        var level = event.getServer().overworld();
        try {
            check(ModList.get().isLoaded("voxy") == Boolean.getBoolean("sableProbe.withVoxy"), "Voxy presence matches scenario");
            if (++ticks < 120) return;
            int phase = (ticks - 120) % 100;
            if (phase == 0 && rounds < 3) { createBeam(level); rounds++; }
            if (phase == 70 && ship != null) {
                check(ship.getTrackingPlayers().size() == 1, "one player tracks structure");
                var container = SubLevelContainer.getContainer(level);
                container.removeForceLoadTicket(ship, SubLevelLoadingTicketType.COMMAND_FORCED, Unit.INSTANCE);
                container.removeSubLevel(ship, SubLevelRemovalReason.REMOVED);
                ship = null;
            }
            if (ticks == (Boolean.getBoolean("sableProbe.faults") ? 450 : 420)) {
                for (long chunk : forcedParents) level.setChunkForced(ChunkPos.getX(chunk), ChunkPos.getZ(chunk), false);
                var events = PacketTrace.events();
                check(events.stream().filter(e -> e.event().equals("ClientboundFinalizeSubLevelPacket:after")).count() == 3,
                        "all three structures finalized on client");
                check(events.stream().filter(e -> e.event().equals("ClientboundStopTrackingSubLevelPacket:after")).count() == 3,
                        "all three structures removed on client");
                check(events.stream().filter(e -> e.event().equals("snapshot") && e.present()).count() >= 3,
                        "client receives usable snapshots");
                check(SnapshotFaults.failures().isEmpty(), "injected packet checks: " + SnapshotFaults.failures());
                var result = new LinkedHashMap<String, Object>();
                result.put("state", "passed"); result.put("ticks", ticks); result.put("rounds", rounds);
                result.put("voxyPresent", ModList.get().isLoaded("voxy"));
                result.put("snapshotCount", events.stream().filter(e -> e.event().equals("snapshot")).count());
                result.put("missingSnapshots", events.stream().filter(e -> e.event().equals("snapshot") && !e.present()).count());
                result.put("appliedSnapshots", events.stream().filter(e -> e.event().equals("applied")).count());
                result.put("faultChecks", SnapshotFaults.checks());
                result.put("inbox", SnapshotFaults.stats());
                result.put("loadedMods", ModList.get().getMods().stream().map(m -> m.getModId()).sorted().toList());
                Files.writeString(Path.of("packet-trace.jsonl"), PacketTrace.jsonLines());
                Files.writeString(Path.of("result.json"), new GsonBuilder().setPrettyPrinting().create().toJson(result));
                System.out.println("SABLE_UDP_PROBE PASS " + result);
                finish();
            }
        } catch (Throwable failure) {
            Files.writeString(Path.of("failed.txt"), failure.toString());
            Files.writeString(Path.of("packet-trace.jsonl"), PacketTrace.jsonLines());
            failure.printStackTrace();
            finish();
        }
    }

    private static void createBeam(ServerLevel level) {
        var player = level.players().getFirst();
        for (int x = (int) Math.floor(player.getX() + 256) >> 4; x <= (int) Math.floor(player.getX() + 320) >> 4; x++) {
            int z = (int) Math.floor(player.getZ()) >> 4;
            if (level.setChunkForced(x, z, true)) forcedParents.add(ChunkPos.asLong(x, z));
        }
        var pose = new Pose3d();
        pose.position().set(player.getX() + 256, 150, player.getZ());
        var container = SubLevelContainer.getContainer(level);
        ship = (ServerSubLevel) container.allocateNewSubLevel(pose);
        var plot = ship.getPlot();
        var origin = plot.getCenterBlock();
        for (int x = 0; x < 64; x++) {
            var pos = new BlockPos(origin.getX() + x, 64, origin.getZ());
            var chunk = new ChunkPos(pos);
            if (plot.getChunk(plot.toLocal(chunk)) == null) plot.newEmptyChunk(chunk);
            check(plot.getEmbeddedLevelAccessor().setBlock(pos.subtract(origin), Blocks.IRON_BLOCK.defaultBlockState(), 3, 512), "place beam");
        }
        ship.logicalPose().rotationPoint().set(origin.getX(), 64, origin.getZ());
        ship.logicalPose().position().set(player.getX() + 256, 150, player.getZ());
        plot.updateBoundingBox(); ship.updateBoundingBox(); ship.forceUpdateGlobalBounds();
        check(Math.abs(ship.boundingBox().minX() - (player.getX() + 256)) < 2
                && Math.abs(ship.boundingBox().maxX() - ship.boundingBox().minX() - 64) < .01, "valid beam bounds");
        container.addForceLoadTicket(ship, SubLevelLoadingTicketType.COMMAND_FORCED, Unit.INSTANCE);
        System.out.println("SABLE_UDP_PROBE created round=" + (rounds + 1) + " uuid=" + ship.getUniqueId());
    }

    private static void finish() { finished = true; Minecraft.getInstance().execute(() -> Minecraft.getInstance().stop()); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
