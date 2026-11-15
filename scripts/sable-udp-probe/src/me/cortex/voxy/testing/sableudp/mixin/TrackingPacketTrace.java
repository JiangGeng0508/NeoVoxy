package me.cortex.voxy.testing.sableudp.mixin;

import me.cortex.voxy.testing.sableudp.PacketTrace;
import me.cortex.voxy.testing.sableudp.SnapshotFaults;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = {
        "dev.ryanhcode.sable.network.packets.tcp.ClientboundStartTrackingSubLevelPacket",
        "dev.ryanhcode.sable.network.packets.tcp.ClientboundFinalizeSubLevelPacket",
        "dev.ryanhcode.sable.network.packets.tcp.ClientboundStopTrackingSubLevelPacket"
}, remap = false)
public class TrackingPacketTrace {
    @Shadow(remap = false) @Final private long plotCoordinate;

    @Inject(method = "handle", at = @At("HEAD"), remap = false)
    private void traceBefore(CallbackInfo ci) {
        PacketTrace.record(getClass().getSimpleName() + ":before", plotCoordinate, -1, "TCP", Minecraft.getInstance().level);
    }

    @Inject(method = "handle", at = @At("RETURN"), remap = false)
    private void traceAfter(CallbackInfo ci) {
        PacketTrace.record(getClass().getSimpleName() + ":after", plotCoordinate, -1, "TCP", Minecraft.getInstance().level);
        if (getClass().getSimpleName().equals("ClientboundFinalizeSubLevelPacket")) SnapshotFaults.finalized(plotCoordinate);
        if (getClass().getSimpleName().equals("ClientboundStopTrackingSubLevelPacket")) SnapshotFaults.removed(plotCoordinate);
    }
}
