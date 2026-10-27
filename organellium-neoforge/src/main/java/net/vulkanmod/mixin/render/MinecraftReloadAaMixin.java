// [DELTA] Organellium (2026-10-13): al recargar recursos (F3+T) se aplican los niveles de
// AA que necesitan estado de device (MSAA) sin reiniciar el mundo.
package net.vulkanmod.mixin.render;

import net.minecraft.client.Minecraft;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.concurrent.CompletableFuture;

@Mixin(Minecraft.class)
public class MinecraftReloadAaMixin {

    @Inject(method = "reloadResourcePacks()Ljava/util/concurrent/CompletableFuture;", at = @At("HEAD"))
    private void organellium$applyAaOnReload(CallbackInfoReturnable<CompletableFuture<Void>> cir) {
        net.vulkanmod.render.aa.AaRuntime.applyOnReload();
    }
}
