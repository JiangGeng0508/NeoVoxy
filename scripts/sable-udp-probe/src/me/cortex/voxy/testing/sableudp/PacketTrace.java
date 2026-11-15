package me.cortex.voxy.testing.sableudp;

import com.google.gson.Gson;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import java.util.ArrayList;
import java.util.List;

/** Read-only packet observations, written at the end to avoid synchronous I/O in packet handlers. */
public final class PacketTrace {
    public record Entry(long sequence, long nanos, String thread, String event, long plot,
                        int tick, String mode, boolean present, String dimension) {}
    private static final List<Entry> EVENTS = new ArrayList<>();
    public static synchronized void record(String event, long plot, int tick, String mode, Level level) {
        var container = level == null ? null : SubLevelContainer.getContainer(level);
        boolean present = container != null && container.getSubLevel(ChunkPos.getX(plot), ChunkPos.getZ(plot)) != null;
        EVENTS.add(new Entry(EVENTS.size(), System.nanoTime(), Thread.currentThread().getName(), event,
                plot, tick, mode, present, level == null ? "null" : level.dimension().location().toString()));
    }
    public static synchronized List<Entry> events() { return List.copyOf(EVENTS); }
    public static synchronized String jsonLines() {
        var gson = new Gson();
        return String.join("\n", EVENTS.stream().map(gson::toJson).toList()) + "\n";
    }
}
