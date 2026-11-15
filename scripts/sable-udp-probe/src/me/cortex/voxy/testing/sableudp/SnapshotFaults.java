package me.cortex.voxy.testing.sableudp;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import net.minecraft.client.Minecraft;
import org.joml.Vector3f;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Test-only deterministic packets enter Sable's real public UDP handler. */
public final class SnapshotFaults {
    private record Initial(int tick, Pose3d pose) {}
    private static final Map<Long, Initial> initial = new HashMap<>();
    private static final List<String> failures = new ArrayList<>();
    private static int checks;
    private static volatile Object latestStats;

    public static void beforeStart(long plot, int tick, Pose3d pose) {
        if (!Boolean.getBoolean("sableProbe.faults")) return;
        initial.put(plot, new Initial(tick, new Pose3d(pose)));
        send(plot, tick + 2, pose);
        send(plot, tick + 1, pose);
        check(count(plot, tick + 2) == 0, "early packet waits for creation");
    }

    public static void finalized(long plot) {
        if (!Boolean.getBoolean("sableProbe.faults")) return;
        var start = initial.get(plot);
        check(count(plot, start.tick + 2) == 1, "latest early packet replayed exactly once");
        check(count(plot, start.tick + 1) == 0, "superseded early packet not delivered");
        long before = appliedCount();
        send(plot, start.tick + 2, start.pose);
        send(plot, start.tick - 1, start.pose);
        check(appliedCount() == before, "duplicate and old lifetime packet cannot move live structure");
        send(plot, start.tick + 3, start.pose);
        check(count(plot, start.tick + 3) == 1, "new live snapshot delivered");
    }

    public static void removed(long plot) {
        if (!Boolean.getBoolean("sableProbe.faults")) return;
        var start = initial.get(plot);
        long before = appliedCount();
        send(plot, start.tick + 3, start.pose);
        check(appliedCount() == before, "late packet after deletion cannot resurrect a structure");
    }

    private static void send(long plot, int tick, Pose3d pose) {
        new ClientboundSableSnapshotDualPacket(tick, List.of(new ClientboundSableSnapshotDualPacket.Entry(
                plot, new Pose3d(pose), new Vector3f(), new Vector3f()))).handleClient(Minecraft.getInstance().level);
        PacketTrace.record("injected", plot, tick, "UDP", Minecraft.getInstance().level);
    }

    private static long count(long plot, int tick) {
        return PacketTrace.events().stream().filter(e -> e.event().equals("applied") && e.plot() == plot && e.tick() == tick).count();
    }
    private static long appliedCount() { return PacketTrace.events().stream().filter(e -> e.event().equals("applied")).count(); }
    private static synchronized void check(boolean passed, String message) { checks++; if (!passed) failures.add(message); }

    public static void captureStats() {
        if (!Boolean.getBoolean("sableProbe.withVoxy")) return;
        var level = Minecraft.getInstance().level;
        if (level == null) return;
        Object container = SubLevelContainer.getContainer(level);
        if (container == null) return;
        try {
            Object inbox = container.getClass().getMethod("voxy$snapshotInbox").invoke(container);
            latestStats = inbox.getClass().getMethod("stats").invoke(inbox);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Sable snapshot fix did not attach", failure);
        }
    }
    public static Object stats() { return latestStats; }
    public static synchronized int checks() { return checks; }
    public static synchronized List<String> failures() { return List.copyOf(failures); }
}
