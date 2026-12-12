// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// CUANDO SE SUELTAN LOS INTERMEDIOS DEL HORNEADO.
//
// El punto exacto es DESPUES de `ClientHooks.onModelBake`: ese evento es la ultima vez que un mod
// puede mirar legitimamente el `ModelBakery`, asi que hasta ahi todo se conserva. Despues, lo que
// queda es peso muerto: el registro de modelos horneados (`bakedTopLevelModels`) y los grupos por
// estado (`modelGroups`, que SI se usan en juego) no se tocan; solo se sueltan los caches internos.
//
// Se cuelga del INVOKE y no del RETURN de `apply` para no nombrar a `ReloadState` (clase privada). (o_-)
package team.visceral.organellium.render.mixin.memoria;

import net.minecraft.client.resources.model.ModelBakery;
import net.minecraft.client.resources.model.ModelManager;
import net.vulkanmod.Initializer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.model.InternerFormas;
import team.visceral.organellium.render.model.InternerQuads;
import team.visceral.organellium.render.model.ModelBakeryLimpieza;

@Mixin(ModelManager.class)
public abstract class ModelManagerMemoriaMixin {

    @Shadow private ModelBakery modelBakery;

    @Inject(method = "apply",
            at = @At(value = "INVOKE", shift = At.Shift.AFTER,
                    target = "Lnet/neoforged/neoforge/client/ClientHooks;onModelBake(Lnet/minecraft/client/resources/model/ModelManager;Ljava/util/Map;Lnet/minecraft/client/resources/model/ModelBakery;)V"))
    private void organellium$soltarIntermedios(CallbackInfo ci) {
        if (this.modelBakery instanceof ModelBakeryLimpieza limpieza) {
            limpieza.organellium$limpiarCaches();
        }
        Initializer.LOGGER.info("[memoria] {}", InternerQuads.resumen());
        Initializer.LOGGER.info("[memoria] {}", InternerFormas.resumen());
    }
}
