package me.cortex.voxy.client.mixin.sable;

import dev.ryanhcode.sable.companion.math.Pose3d;
import me.cortex.voxy.client.compat.sable.SableSnapshotInbox;
import me.cortex.voxy.client.compat.sable.SableSnapshotOwner;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "dev.ryanhcode.sable.api.sublevel.ClientSubLevelContainer", remap = false)
public class MixinSableSnapshotContainer implements SableSnapshotOwner {
    @Unique private final SableSnapshotInbox<Pose3d> voxy$snapshots = new SableSnapshotInbox<>(256, 2_000_000_000L);
    @Override public SableSnapshotInbox<Pose3d> voxy$snapshotInbox() { return this.voxy$snapshots; }
    @Inject(method = "tick()V", at = @At("HEAD"), remap = false)
    private void voxy$expirePending(CallbackInfo ci) { this.voxy$snapshots.expire(System.nanoTime()); }
}
