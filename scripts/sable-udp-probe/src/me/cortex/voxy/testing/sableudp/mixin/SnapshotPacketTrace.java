package me.cortex.voxy.testing.sableudp.mixin;

import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.PacketReceiveMode;
import me.cortex.voxy.testing.sableudp.PacketTrace;
import net.minecraft.world.level.Level;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;

@Mixin(targets = "dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket", remap = false)
public class SnapshotPacketTrace {
    @Shadow(remap = false) @Final private int interpolationTick;
    @Shadow(remap = false) @Final private List<ClientboundSableSnapshotDualPacket.Entry> entries;

    @Inject(method = "handleClient(Lnet/minecraft/world/level/Level;)V", at = @At("HEAD"), remap = false)
    private void traceUdp(Level level, CallbackInfo ci) {
        for (var entry : entries) PacketTrace.record("snapshot", entry.plotCoordinate(), interpolationTick, "UDP", level);
    }

    @Inject(method = "handle", at = @At("HEAD"), remap = false)
    private void traceTcp(CallbackInfo ci) {
        for (var entry : entries) PacketTrace.record("snapshot", entry.plotCoordinate(), interpolationTick, "TCP", Minecraft.getInstance().level);
    }
}
