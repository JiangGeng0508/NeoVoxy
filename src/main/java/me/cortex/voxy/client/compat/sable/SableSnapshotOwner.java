package me.cortex.voxy.client.compat.sable;

import dev.ryanhcode.sable.companion.math.Pose3d;

public interface SableSnapshotOwner {
    SableSnapshotInbox<Pose3d> voxy$snapshotInbox();
}
