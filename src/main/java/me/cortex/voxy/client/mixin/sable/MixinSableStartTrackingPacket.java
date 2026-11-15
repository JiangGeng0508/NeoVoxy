package me.cortex.voxy.client.mixin.sable;

import me.cortex.voxy.client.compat.sable.SableClientSnapshots;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "dev.ryanhcode.sable.network.packets.tcp.ClientboundStartTrackingSubLevelPacket", remap = false)
public class MixinSableStartTrackingPacket {
    @Shadow(remap = false) @Final private long plotCoordinate;
    @Shadow(remap = false) @Final private int gameTick;
    @Inject(method = "handle", at = @At("RETURN"), remap = false)
    private void voxy$startSnapshotLifetime(CallbackInfo ci) {
        SableClientSnapshots.start(Minecraft.getInstance().level, this.plotCoordinate, this.gameTick);
    }
}
