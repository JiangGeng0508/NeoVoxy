package me.cortex.voxy.commonImpl.compat.sable;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.ticket.SubLevelLoadingTicketType;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.sublevel.ServerSubLevel;
import dev.ryanhcode.sable.sublevel.storage.SubLevelRemovalReason;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import me.cortex.voxy.client.config.VoxyConfig;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Unit;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/** Runs only in a copied world. One native Sable force-load owner represents another loading source. */
@EventBusSubscriber(modid = "voxy", value = Dist.CLIENT)
public final class SableLoadingSmoke {
    private static int ticks, peakTickets, peakRequests;
    private static int warmup;
    private static ServerSubLevel ship;
    private static long lightChunk;
    private static boolean lightDirty;
    private static boolean finished;
    private static final LongSet forcedParents = new LongOpenHashSet();

    @SubscribeEvent public static void tick(ServerTickEvent.Post event) throws Exception {
        if (finished || !Boolean.getBoolean("voxy.sableLoadingSmoke") || event.getServer().getPlayerList().getPlayers().isEmpty()) return;
        if (++warmup <= 100) return;
        ServerLevel level = event.getServer().overworld();
        try {
            if (++ticks > 900) throw new AssertionError("Sable loading probe timeout");
            if (ticks == 20) {
                check(SableContraptionRenderDistance.getLoadPolicy(level).rangeBlocks() == 0, "default loading disabled");
                var player = level.players().getFirst();
                // Finish potentially blocking parent terrain preparation before publishing a structure.
                for (int x = (int) Math.floor(player.getX() + 256) >> 4;
                     x <= (int) Math.floor(player.getX() + 320) >> 4; x++) {
                    int z = (int) Math.floor(player.getZ()) >> 4;
                    if (level.setChunkForced(x, z, true)) forcedParents.add(ChunkPos.asLong(x, z));
                }
                var pose = new Pose3d();
                pose.position().set(player.getX() + 256, 150, player.getZ());
                var container = SubLevelContainer.getContainer(level);
                check(container != null, "Sable container present");
                ship = (ServerSubLevel) container.allocateNewSubLevel(pose);
                var plot = ship.getPlot();
                var origin = plot.getCenterBlock();
                // A connected 64-block beam spans enough chunks to exercise multiple admission ticks.
                for (int x = 0; x < 64; x++) {
                    BlockPos pos = new BlockPos(origin.getX() + x, 64, origin.getZ());
                    var chunk = new ChunkPos(pos);
                    if (plot.getChunk(plot.toLocal(chunk)) == null) plot.newEmptyChunk(chunk);
                    check(plot.getEmbeddedLevelAccessor().setBlock(pos.subtract(origin), Blocks.IRON_BLOCK.defaultBlockState(), 3, 512), "place beam");
                }
                // Block insertion updates Sable's center of mass and pose; position the completed beam.
                ship.logicalPose().rotationPoint().set(origin.getX(), 64, origin.getZ());
                ship.logicalPose().position().set(player.getX() + 256, 150, player.getZ());
                plot.updateBoundingBox();
                ship.updateBoundingBox();
                ship.forceUpdateGlobalBounds();
                System.out.println("SABLE_LOADING_SMOKE pose=" + ship.logicalPose() + " origin=" + origin
                        + " plot=" + plot.getBoundingBox().minX() + "," + plot.getBoundingBox().maxX()
                        + " bounds=" + ship.boundingBox().minX() + "," + ship.boundingBox().maxX()
                        + " player=" + player.getX());
                check(Math.abs(ship.boundingBox().minX() - (player.getX() + 256)) < 2
                        && ship.boundingBox().maxX() - ship.boundingBox().minX() >= 63
                        && ship.boundingBox().maxX() - ship.boundingBox().minX() <= 65,
                        "beam has bounded world coordinates: " + ship.boundingBox().minX() + "," + ship.boundingBox().maxX());
                container.addForceLoadTicket(ship, SubLevelLoadingTicketType.COMMAND_FORCED, Unit.INSTANCE);
                System.out.println("SABLE_LOADING_SMOKE created bounds=" + ship.boundingBox());
            }
            if (ticks > 20 && ticks < 100) {
                check(tickets(level) == 0, "default mode must not acquire Voxy tickets");
                var subscriptions = subscriptions(level);
                if (subscriptions != null && lightChunk == 0) {
                    Long2IntOpenHashMap counts = field(SableLightSubscriptions.class, subscriptions, "counts");
                    if (!counts.isEmpty()) {
                        lightChunk = counts.keySet().iterator().nextLong();
                        level.setBlock(new BlockPos(ChunkPos.getX(lightChunk) * 16, 200, ChunkPos.getZ(lightChunk) * 16),
                                Blocks.GLOWSTONE.defaultBlockState(), 3);
                    }
                }
                if (subscriptions != null && subscriptions.dirty.containsKey(lightChunk)) lightDirty = true;
            }
            if (ticks == 100) {
                check(ship != null && !ship.isRemoved(), "native owner retains real structure");
                check(lightDirty, "naturally loaded structure receives parent dirty hook without Voxy tickets");
                Minecraft.getInstance().execute(() -> {
                    VoxyConfig.CONFIG.sableLodForceLoading = true;
                    VoxyConfig.CONFIG.sableLodLoadDistanceChunks = 32;
                    VoxyConfig.CONFIG.sableLodLoadBudget = 4;
                    VoxyConfig.CONFIG.syncSableContraptionRenderDistance();
                });
            }
            if (ticks > 100 && ticks < 300) {
                peakTickets = Math.max(peakTickets, tickets(level));
                Map<?, ?> signatures = field(SableLodChunkManager.class, null, "SIGNATURES");
                Object signature = signatures.get(level);
                if (signature != null) {
                    SableLoadScheduler scheduler = field(signature.getClass(), signature, "scheduler");
                    int requests = field(SableLoadScheduler.class, scheduler, "admittedThisTick");
                    peakRequests = Math.max(peakRequests, requests);
                    check(requests <= 4, "per-tick request budget");
                }
            }
            if (ticks == 300) {
                check(peakTickets > 4 && peakRequests > 0, "active loading exercised across ticks");
                Minecraft.getInstance().execute(() -> {
                    VoxyConfig.CONFIG.sableLodForceLoading = false;
                    VoxyConfig.CONFIG.syncSableContraptionRenderDistance();
                });
            }
            if (ticks == 340) {
                check(tickets(level) == 0, "turning off releases Voxy tickets");
                check(SableContraptionRenderDistance.getRangeBlocks(level) > 512, "display radius remains independent");
                var container = SubLevelContainer.getContainer(level);
                container.removeForceLoadTicket(ship, SubLevelLoadingTicketType.COMMAND_FORCED, Unit.INSTANCE);
                container.removeSubLevel(ship, SubLevelRemovalReason.REMOVED);
                for (long chunk : forcedParents) level.setChunkForced(ChunkPos.getX(chunk), ChunkPos.getZ(chunk), false);
            }
            if (ticks == 380) {
                check(subscriptions(level) == null, "removed structure releases its subscriptions");
                Files.writeString(Path.of("sable-loading-pass.json"), "{\"state\":\"passed\",\"ticks\":" + ticks
                        + ",\"peakTickets\":" + peakTickets + ",\"peakRequests\":" + peakRequests
                        + ",\"naturalLightDirty\":" + lightDirty + "}");
                System.out.println("SABLE_LOADING_SMOKE PASS peakTickets=" + peakTickets + " peakRequests=" + peakRequests);
                finished = true;
                Minecraft.getInstance().execute(() -> Minecraft.getInstance().stop());
            }
        } catch (Throwable failure) {
            finished = true;
            Files.writeString(Path.of("sable-loading-failed.txt"), failure.toString());
            failure.printStackTrace();
            Minecraft.getInstance().execute(() -> Minecraft.getInstance().stop());
        }
    }

    private static int tickets(ServerLevel level) throws Exception {
        LongSet ticking = field(ServerLevel.class, level, "voxy$sableTrackedTickingChunks");
        LongSet full = field(ServerLevel.class, level, "voxy$sableTrackedFullChunks");
        return ticking.size() + full.size();
    }

    private static SableLightSubscriptions subscriptions(ServerLevel level) throws Exception {
        Map<?, ?> subscriptions = field(SableParentChunkLightSync.class, null, "SUBSCRIPTIONS");
        return (SableLightSubscriptions) subscriptions.get(level);
    }

    @SuppressWarnings("unchecked") private static <T> T field(Class<?> type, Object target, String name) throws Exception {
        var field = type.getDeclaredField(name);
        field.setAccessible(true);
        return (T) field.get(target);
    }
    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
