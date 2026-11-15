package me.cortex.voxy.testing.sableudp.mixin;

import dev.ryanhcode.sable.companion.math.Pose3d;
import me.cortex.voxy.testing.sableudp.SnapshotFaults;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "dev.ryanhcode.sable.network.packets.tcp.ClientboundStartTrackingSubLevelPacket", remap = false)
public class EarlySnapshotInjection {
    @Shadow(remap = false) @Final private long plotCoordinate;
    @Shadow(remap = false) @Final private int gameTick;
    @Shadow(remap = false) @Final private Pose3d pose;
    @Inject(method = "handle", at = @At("HEAD"), remap = false)
    private void injectEarly(CallbackInfo ci) { SnapshotFaults.beforeStart(plotCoordinate, gameTick, pose); }
}
