package me.cortex.voxy.client.compat.sable;

import net.neoforged.fml.loading.LoadingModList;

/** Only the reproduced and verified packet ABI; no Sable types during Mixin bootstrap. */
public final class SablePacketCompatGate {
    public static boolean supported() {
        var mods = LoadingModList.get();
        var file = mods == null ? null : mods.getModFileById("sable");
        return file != null && file.getMods().stream().anyMatch(mod -> mod.getModId().equals("sable")
                && mod.getVersion().toString().equals("2.0.5"));
    }
    private SablePacketCompatGate() {}
}
