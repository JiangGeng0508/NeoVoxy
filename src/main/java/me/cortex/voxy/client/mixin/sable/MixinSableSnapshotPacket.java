package me.cortex.voxy.client.mixin.sable;

import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.PacketReceiveMode;
import me.cortex.voxy.client.compat.sable.SableClientSnapshots;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import java.util.List;

@Mixin(targets = "dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket", remap = false)
public class MixinSableSnapshotPacket {
    @Shadow(remap = false) @Final private int interpolationTick;
    @Shadow(remap = false) @Final private List<ClientboundSableSnapshotDualPacket.Entry> entries;

    @Inject(method = "handleClient(Lnet/minecraft/world/level/Level;Ldev/ryanhcode/sable/network/packets/PacketReceiveMode;)V",
            at = @At("HEAD"), cancellable = true, remap = false)
    private void voxy$orderSnapshots(Level level, PacketReceiveMode mode, CallbackInfo ci) {
        SableClientSnapshots.receive(level, this.interpolationTick, this.entries, mode);
        if (mode == PacketReceiveMode.UDP) ci.cancel();
    }
}
