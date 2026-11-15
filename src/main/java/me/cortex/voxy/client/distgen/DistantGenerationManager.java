package me.cortex.voxy.client.distgen;

import me.cortex.voxy.client.VoxyClientInstance;
import me.cortex.voxy.client.VoxyClientNetwork;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.client.core.IGetVoxyRenderSystem;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.compat.sable.SableLoadingPressure;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.client.event.ClientTickEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Drives {@link DistantWorldGenerator}s from the integrated server's tick loop.
 *
 * Runs automatically in singleplayer/LAN-host when Voxy + ingest + distant generation
 * are enabled. Dedicated servers never have a Voxy instance on this dist, so the
 * tick handler is inert there.
 *
 * Generator state is owned by the server thread. The client publishes an immutable
 * downstream snapshot and the command pause flag across threads.
 */
@EventBusSubscriber(modid = "voxy", value = Dist.CLIENT)
public class DistantGenerationManager {
    private static final int BITMAP_SAVE_INTERVAL_TICKS = 20*60;//60 seconds
    private static final GenerationBackpressure BACKPRESSURE = new GenerationBackpressure();
    private record Downstream(VoxyClientInstance owner, int mesh, double network, double meshMemory, double nodeQueues) {}
    private static volatile Downstream downstream = new Downstream(null, 0, 0, 0, 0);
    private static VoxyClientInstance generationOwner;

    @SubscribeEvent
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!(VoxyCommon.getInstance() instanceof VoxyClientInstance instance)) {
            downstream = new Downstream(null, 0, 0, 0, 0);
            SableLoadingPressure.publishClient(null, 0, 45_000_000L);
            return;
        }
        // Resolve the renderer on its owning client thread; the server reads only immutable counts.
        var renderer = IGetVoxyRenderSystem.getNullable();
        var network = VoxyClientNetwork.ingestionStats();
        downstream = new Downstream(instance, renderer == null ? 0 : renderer.getPendingMeshCount(),
                network == null ? 0 : network.pressure(), renderer == null ? 0 : renderer.getMeshResultPressure(),
                renderer == null ? 0 : renderer.getNodeQueuePressure());
        var pressure = downstream;
        SableLoadingPressure.publishClient(instance,
                Math.max(pressure.mesh() / 2000.0, Math.max(pressure.network(),
                        Math.max(pressure.meshMemory(), pressure.nodeQueues()))),
                VoxyConfig.CONFIG.distantGenMaxMspt * 1_000_000L);
    }

    //ConcurrentHashMap only because the client command thread reads it for /voxy distantgen status;
    // all mutation happens on the server thread
    private static final Map<ServerLevel, DistantWorldGenerator> GENERATORS = new ConcurrentHashMap<>();
    private static volatile boolean paused = false;
    private static int tickCounter = 0;

    //When the standalone Groundwork pregenerator is installed it handles distant generation and
    // feeds voxy through its bridge - running both would generate everything twice
    private static Boolean groundworkPresent;

    private static boolean isGroundworkPresent() {
        if (groundworkPresent == null) {
            groundworkPresent = net.neoforged.fml.ModList.get().isLoaded("groundwork");
        }
        return groundworkPresent;
    }

    @SubscribeEvent
    public static void onServerTick(ServerTickEvent.Post event) {
        if (isGroundworkPresent()) {
            return;
        }
        var cfg = VoxyConfig.CONFIG;
        boolean active = cfg.enabled && cfg.ingestEnabled && cfg.distantGenEnabled && !paused
                && VoxyCommon.getInstance() instanceof VoxyClientInstance;
        if (!active) {
            if (!GENERATORS.isEmpty()) {
                shutdownAll();
            }
            return;
        }
        var instance = (VoxyClientInstance) VoxyCommon.getInstance();
        var server = event.getServer();
        if (generationOwner != instance) {
            shutdownAll();
            generationOwner = instance;
        }

        //Backpressure: never enqueue faster than the rest of the pipeline can drain
        var pressure = downstream;

        for (ServerLevel level : server.getAllLevels()) {
            var players = level.players();
            var generator = GENERATORS.get(level);
            if (me.cortex.voxy.client.compat.seedgen.SeedGenCompat.ownsGeneration(level.dimension())) {
                if (generator != null) {
                    generator.shutdown();
                    GENERATORS.remove(level);
                }
                continue;
            }
            if (generator == null) {
                if (players.isEmpty()) {
                    continue;//Dont create generators for empty dimensions
                }
                generator = new DistantWorldGenerator(level, instance.getStorageBasePath().resolve("distantgen"));
                GENERATORS.put(level, generator);
            }
            generator.harvest();
            // Harvest can enqueue many sections; recheck at each dimension's admission boundary.
            boolean allowNewWork = BACKPRESSURE.allow(instance.getIngestService().getTaskCount(),
                    instance.getSavingTaskCount(), pressure.owner() == instance ? pressure.mesh() : 0,
                    pressure.owner() == instance ? pressure.network() : 0,
                    pressure.owner() == instance ? pressure.meshMemory() : 0,
                    instance.getIngestService().getStats().pressure(),
                    pressure.owner() == instance ? pressure.nodeQueues() : 0,
                    server.getAverageTickTimeNanos(), cfg.distantGenMaxMspt * 1_000_000L);
            ServerPlayer player = players.isEmpty() ? null : players.get(0);
            if (allowNewWork && player != null) {
                generator.topUp(player, cfg.distantGenMaxInFlight, cfg.distantGenRadius);
            }
        }

        if (++tickCounter >= BITMAP_SAVE_INTERVAL_TICKS) {
            tickCounter = 0;
            for (var generator : GENERATORS.values()) {
                generator.saveIfDirty();
            }
        }
    }

    @SubscribeEvent
    public static void onServerStopping(ServerStoppingEvent event) {
        shutdownAll();
    }

    private static void shutdownAll() {
        for (var generator : GENERATORS.values()) {
            generator.shutdown();
        }
        GENERATORS.clear();
        generationOwner = null;
        BACKPRESSURE.reset();
    }

    public static void setPaused(boolean pause) {
        paused = pause;
    }

    public static boolean isPaused() {
        return paused;
    }

    /** Snapshot of per-dimension status lines. Only for display; read from any thread. */
    public static List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        if (BACKPRESSURE.paused()) lines.add("Backpressure: waiting for downstream queues / MSPT to recover");
        for (var generator : GENERATORS.values()) {
            lines.add(generator.getLevel().dimension().location() + ": "
                    + generator.describeStatus(VoxyConfig.CONFIG.distantGenRadius));
        }
        return lines;
    }

    /** Reset progress for the given level (must be scheduled onto the server thread). */
    public static boolean resetLevel(ServerLevel level) {
        var generator = GENERATORS.remove(level);
        if (generator == null) {
            return false;
        }
        generator.reset();
        return true;
    }
}
