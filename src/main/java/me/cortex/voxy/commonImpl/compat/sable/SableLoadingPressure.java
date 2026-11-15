package me.cortex.voxy.commonImpl.compat.sable;

import me.cortex.voxy.commonImpl.VoxyInstance;
import me.cortex.voxy.commonImpl.VoxyServerInstance;

/** Counts only; never accesses a client renderer from the server thread. */
public final class SableLoadingPressure {
    private record ClientSnapshot(VoxyInstance owner, double pressure, long maxTickNanos) {}
    private static volatile ClientSnapshot client = new ClientSnapshot(null, 0, 45_000_000L);
    private boolean paused;

    public static void publishClient(VoxyInstance owner, double pressure, long maxTickNanos) {
        client = new ClientSnapshot(owner, pressure, maxTickNanos);
    }

    boolean allow(VoxyInstance instance, long tickNanos, boolean dedicated) {
        double pressure = 0;
        long maxTickNanos = 50_000_000L;
        if (instance != null) {
            pressure = Math.max(instance.getIngestService().getStats().pressure(),
                    Math.max(instance.getIngestService().getTaskCount() / 2000.0, instance.getSavingTaskCount() / 1200.0));
            ClientSnapshot snapshot = client;
            if (!dedicated && snapshot.owner() == instance) {
                pressure = Math.max(pressure, snapshot.pressure());
                maxTickNanos = snapshot.maxTickNanos();
            }
            if (instance instanceof VoxyServerInstance server) {
                // Completed cached payloads are evictable; counting them would prevent recovery.
                pressure = Math.max(pressure, Math.max(server.preparationStats().inFlight() / 64.0,
                        server.updateStats().pending() / 2048.0));
            }
        }
        return this.allow(pressure, tickNanos, maxTickNanos);
    }

    boolean allow(double pressure, long tickNanos, long maxTickNanos) {
        if (this.paused) {
            if (pressure < 0.50 && tickNanos < maxTickNanos * 0.90) this.paused = false;
        } else if (pressure > 0.75 || tickNanos >= maxTickNanos) this.paused = true;
        return !this.paused;
    }
}
