// [DELTA] (2026-10-28) - Module: neoforge
//
// C: INTERCEPCION DE `TreeFeature.place`. El punto exacto donde el arbol deja de dibujarse en CPU.
//
// Con la bandera apagada (o sin lote abierto, o con un config que no sepamos mapear) NO se cancela:
// vanilla dibuja el arbol como siempre, linea por linea. Solo se cancela cuando `apuntar` acepta la
// peticion, y entonces el conector se compromete a aplicarla al cerrar el lote.
//
// EL RNG: se consume UN `nextLong()` del `RandomSource` de la feature para sembrar nuestro arbol. Es
// determinista porque ese RNG es posicional (`setFeatureSeed(seed, indice, paso)`), asi que la misma
// posicion y el mismo indice dan siempre la misma semilla — aunque el arbol resultante no sea el de
// Mojang (criterio L11-L12: determinismo y contratos, no identidad). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.features.ArbolesConector;

@Mixin(TreeFeature.class)
public abstract class TreeFeaturePlaceMixin {

    @Inject(method = "place", at = @At("HEAD"), cancellable = true)
    private void organellium$gpu(FeaturePlaceContext<TreeConfiguration> ctx,
                                 CallbackInfoReturnable<Boolean> cir) {
        if (!ArbolesConector.ON) {
            return; // camino vanilla exacto
        }
        if (ArbolesConector.apuntar(ctx)) {
            // El conector se compromete a aplicar este arbol al cerrar el lote del chunk.
            cir.setReturnValue(Boolean.TRUE);
        }
    }
}