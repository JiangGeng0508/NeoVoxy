package me.cortex.voxy.client.mixin.sable;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.ryanhcode.sable.network.client.SableClientNetworkEventLoop;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotDualPacket;
import dev.ryanhcode.sable.network.packets.ClientboundSableSnapshotInfoDualPacket;
import dev.ryanhcode.sable.network.udp.AddressedSableUDPPacket;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "dev.ryanhcode.sable.network.udp.handler.SableUDPChannelHandlerClient", remap = false)
public class MixinSableUdpClientHandler {
    @WrapOperation(method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Ldev/ryanhcode/sable/network/udp/AddressedSableUDPPacket;)V",
            at = @At(value = "INVOKE", target = "Ldev/ryanhcode/sable/network/client/SableClientNetworkEventLoop;tell(Ljava/lang/Runnable;)V"), remap = false)
    private void voxy$bindQueuedSnapshot(SableClientNetworkEventLoop loop, Runnable task, Operation<Void> original,
                                         ChannelHandlerContext context, AddressedSableUDPPacket packet) {
        if (!(packet.packet() instanceof ClientboundSableSnapshotDualPacket)
                && !(packet.packet() instanceof ClientboundSableSnapshotInfoDualPacket)) {
            original.call(loop, task);
            return;
        }
        var minecraft = Minecraft.getInstance();
        var level = minecraft.level;
        var connection = minecraft.getConnection();
        original.call(loop, (Runnable) () -> {
            if (level != null && connection != null && minecraft.level == level && minecraft.getConnection() == connection) {
                task.run();
            }
        });
    }
}
