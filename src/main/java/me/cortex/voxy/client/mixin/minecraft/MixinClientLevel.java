package me.cortex.voxy.client.mixin.minecraft;

import me.cortex.voxy.client.ClientSectionIngest;
import me.cortex.voxy.client.VoxyClientNetwork;
import me.cortex.voxy.client.config.VoxyConfig;
import me.cortex.voxy.commonImpl.VoxyCommon;
import me.cortex.voxy.commonImpl.compat.DomumOrnamentumCompat;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
public abstract class MixinClientLevel {

    @Inject(method = "unload", at = @At("HEAD"))
    private void voxy$flushBeforeUnload(LevelChunk chunk, CallbackInfo ci) {
        ClientSectionIngest.unloading(chunk);
    }

    @Inject(method = "setBlocksDirty", at = @At("TAIL"))
    private void voxy$injectIngestOnStateChange(BlockPos pos, BlockState old, BlockState updated, CallbackInfo cir) {
        if (old == updated) return;

        boolean domumUpdate = DomumOrnamentumCompat.isDomumState(old)
                || DomumOrnamentumCompat.isDomumState(updated);

        var level = (ClientLevel) (Object) this;
        int x = pos.getX() & 15, y = pos.getY() & 15, z = pos.getZ() & 15;
        boolean boundary = x == 0 || x == 15 || y == 0 || y == 15 || z == 0 || z == 15;
        if (!domumUpdate && (!updated.isAir() || !boundary)) {
            // A placement inside an admitted prefix also makes a partial column stale.
            ClientSectionIngest.invalidateColumn(level, pos.getX() >> 4, pos.getZ() >> 4);
            return;
        }
        if (VoxyCommon.getInstance()==null) return;
        if (!VoxyConfig.CONFIG.ingestEnabled) return;//Only ingest if setting enabled
        if (VoxyClientNetwork.isServerAuthoritative()) return;//Server streams LOD data, dont ingest locally

        ClientSectionIngest.submit(level, SectionPos.of(pos));
    }
}
