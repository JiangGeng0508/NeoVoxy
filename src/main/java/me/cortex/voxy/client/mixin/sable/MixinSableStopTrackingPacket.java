package me.cortex.voxy.client.mixin.sable;

import me.cortex.voxy.client.compat.sable.SableClientSnapshots;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "dev.ryanhcode.sable.network.packets.tcp.ClientboundStopTrackingSubLevelPacket", remap = false)
public class MixinSableStopTrackingPacket {
    @Shadow(remap = false) @Final private long plotCoordinate;
    @Inject(method = "handle", at = @At("HEAD"), remap = false)
    private void voxy$endSnapshotLifetime(CallbackInfo ci) {
        SableClientSnapshots.remove(Minecraft.getInstance().level, this.plotCoordinate);
    }
}
