package me.cortex.voxy.testing.sableudp.mixin;

import dev.ryanhcode.sable.api.sublevel.SubLevelContainer;
import dev.ryanhcode.sable.companion.math.Pose3dc;
import dev.ryanhcode.sable.network.packets.PacketReceiveMode;
import dev.ryanhcode.sable.sublevel.ClientSubLevel;
import me.cortex.voxy.testing.sableudp.PacketTrace;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "dev.ryanhcode.sable.network.client.ClientSableInterpolationState", remap = false)
public class InterpolationTrace {
    @Inject(method = "receiveSnapshot", at = @At("RETURN"), remap = false)
    private void trace(ClientSubLevel subLevel, int tick, Pose3dc pose, PacketReceiveMode mode, CallbackInfo ci) {
        var level = subLevel.getLevel();
        var container = SubLevelContainer.getContainer(level);
        var pos = subLevel.getPlot().plotPos;
        long plot = ChunkPos.asLong(pos.x - container.getOrigin().x, pos.z - container.getOrigin().y);
        PacketTrace.record("applied", plot, tick, mode.name(), level);
    }
}
