// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// SONDA DEL `CacheAllInCell` (gate `organellium.fill.probe.interp`, default FALSE).
//
// POR QUE: el contador `ic` de la telemetria W3.10 dice que el INTERPOLADOR se evalua 98.304
// veces por chunk = UNA POR BLOQUE. Si el `CacheAllInCell` se usara como vanilla, el `compute`
// por bloque seria una LECTURA DE ARRAY (`values[(j*cw+k)*cw+i]`) y `ic` seria ~0.
//
// `CacheAllInCell.compute` tiene dos salidas:
//   (a) LECTURA DE ARRAY  -> ctx == NoiseChunk.this y los indices inCellX/Y/Z EN RANGO
//   (b) FALLBACK          -> `noiseFiller.compute(ctx)`: reevalua el ARBOL COMPLETO (y por lo
//                            tanto el interpolador, que devuelve su `value` INCREMENTAL, no el
//                            `lerp3` que usa el cache) => ademas de caro, DIVERGE de vanilla.
// Esta sonda cuenta el total y los fallbacks: reads = total - fallbacks (o_O)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import team.visceral.organellium.worldgen.fastnoise.OrganelliumNoiseFillDispatcher;

@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$CacheAllInCell")
public abstract class CacheAllInCellProbeMixin {

    @Inject(method = "compute", at = @At("HEAD"))
    private void organellium$countTotal(DensityFunction.FunctionContext ctx,
                                        CallbackInfoReturnable<Double> cir) {
        OrganelliumNoiseFillDispatcher.noteCacheCompute();
    }

    /** Cuenta el FALLBACK (cualquiera de las dos ramas que no es la lectura de array). */
    @Redirect(
            method = "compute",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/DensityFunction;compute"
                            + "(Lnet/minecraft/world/level/levelgen/DensityFunction$FunctionContext;)D")
    )
    private double organellium$countFallback(DensityFunction df, DensityFunction.FunctionContext ctx) {
        OrganelliumNoiseFillDispatcher.noteCacheFallback();
        return df.compute(ctx);
    }
}
