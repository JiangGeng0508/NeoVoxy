package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer;
import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.Pose3d;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.PacketReceiveMode;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import java.util.List;

public final class SableClientSnapshots {
    private SableClientSnapshots() {}

    public static void receive(Level level, int tick, List<ClientboundSableSnapshotDualPacket.Entry> entries, PacketReceiveMode mode) {
        if (level == null) return;
        var container = SubLevelContainer.getContainer(level);
        if (!(container instanceof ClientSubLevelContainer client)) return;
        var inbox = ((SableSnapshotOwner) client).voxy$snapshotInbox();
        long now = System.nanoTime();
        for (var entry : entries) {
            if (mode == PacketReceiveMode.TCP) {
                inbox.observeReliable(entry.plotCoordinate(), tick);
            } else if (inbox.offer(entry.plotCoordinate(), tick, now, () -> new Pose3d(entry.pose()))) {
                deliver(client, entry.plotCoordinate(), tick, entry.pose());
            }
        }
    }

    public static void start(Level level, long plot, int tick) {
        if (level == null) return;
        var container = SubLevelContainer.getContainer(level);
        if (!(container instanceof ClientSubLevelContainer client)) return;
        if (!(client.getSubLevel(ChunkPos.getX(plot), ChunkPos.getZ(plot)) instanceof ClientSubLevel)) return;
        var sample = ((SableSnapshotOwner) client).voxy$snapshotInbox().start(plot, tick, System.nanoTime());
        if (sample != null) deliver(client, plot, sample.tick(), sample.value());
    }

    public static void remove(Level level, long plot) {
        if (level != null && SubLevelContainer.getContainer(level) instanceof SableSnapshotOwner owner) {
            owner.voxy$snapshotInbox().remove(plot);
        }
    }

    public static void close(Level level) {
        if (level != null && SubLevelContainer.getContainer(level) instanceof SableSnapshotOwner owner) {
            owner.voxy$snapshotInbox().close();
        }
    }

    private static void deliver(ClientSubLevelContainer client, long plot, int tick, Pose3d pose) {
        if (client.getSubLevel(ChunkPos.getX(plot), ChunkPos.getZ(plot)) instanceof ClientSubLevel subLevel) {
            client.getInterpolation().receiveSnapshot(subLevel, tick, pose, PacketReceiveMode.UDP);
        } else {
            ((SableSnapshotOwner) client).voxy$snapshotInbox().remove(plot);
        }
    }
}
