// [DELTA] (2026-11-13) - Module: neoforge
//
// LA CAPTURA DEL TRIO (semilla, indice, paso) DE CADA FEATURE.
//
// POR QUE HACE FALTA: `ChunkGenerator.applyBiomeDecoration` hace
// `worldgenrandom.setFeatureSeed(seed, indice, paso)` antes de CADA feature, y esa semilla hace el
// PRNG de cada feature INDEPENDIENTE de las demas (`seed + indice + 10000 * paso`). Capturandola se
// puede reproducir el PRNG de una feature que TODAVIA NO HA CORRIDO, que es lo que permite
// planificar todas las menas del paso de una vez y despachar UNA sola vez por chunk en lugar de
// una por feature (9,4 medidas).
//
// ES BARATO Y NO CAMBIA NADA: solo lee tres argumentos que ya estan ahi. Con
// `organellium.menas.plan.sonda` apagada el mixin NI SE APLICA.
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.WorldgenRandom;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.features.MenasPlanSonda;

@Mixin(WorldgenRandom.class)
public abstract class WorldgenRandomSemillaMixin {

    @Inject(method = "setFeatureSeed(JII)V", at = @At("RETURN"))
    private void organellium$capturarSemilla(long seed, int index, int step, CallbackInfo ci) {
        MenasPlanSonda.semillaDeFeature(seed, index, step);
    }
}
