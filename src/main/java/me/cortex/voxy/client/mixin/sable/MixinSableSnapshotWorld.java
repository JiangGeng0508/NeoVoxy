package me.cortex.voxy.client.mixin.sable;

import me.cortex.voxy.client.compat.sable.SableClientSnapshots;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ReceivingLevelScreen;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Minecraft.class)
public class MixinSableSnapshotWorld {
    @Shadow public ClientLevel level;
    @Inject(method = "setLevel", at = @At("HEAD"))
    private void voxy$discardPreviousSnapshots(ClientLevel next, ReceivingLevelScreen.Reason reason, CallbackInfo ci) {
        if (this.level != next) SableClientSnapshots.close(this.level);
    }
    @Inject(method = "clearClientLevel", at = @At("HEAD"))
    private void voxy$closeSnapshots(CallbackInfo ci) { SableClientSnapshots.close(this.level); }
}
