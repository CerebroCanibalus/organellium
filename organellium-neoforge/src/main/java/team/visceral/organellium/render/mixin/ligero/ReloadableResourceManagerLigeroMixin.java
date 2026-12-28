// [DELTA] LIGERO (2026-12-19) - Module: neoforge
//
// Sonda: al empezar una recarga nueva se publica el resumen de la memo de la recarga anterior
// (consultas, aciertos y misses). Una linea por recarga, solo si hubo actividad. (o_-)
package team.visceral.organellium.render.mixin.ligero;

import net.minecraft.server.packs.resources.ReloadInstance;
import net.minecraft.server.packs.resources.ReloadableResourceManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.render.ligero.Ligero;

@Mixin(ReloadableResourceManager.class)
public abstract class ReloadableResourceManagerLigeroMixin {

    @Inject(method = "createReload", at = @At("HEAD"))
    private void ligero$resumenAnterior(CallbackInfoReturnable<ReloadInstance> cir) {
        if (Ligero.activo()) {
            Ligero.logResumen();
        }
    }
}
