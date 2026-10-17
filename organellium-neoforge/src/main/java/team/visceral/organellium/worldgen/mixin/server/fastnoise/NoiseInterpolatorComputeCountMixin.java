// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// CONTADOR DE EVALUACIONES DE INTERPOLADOR (gate `organellium.fill.probe.interp`, default FALSE).
//
// POR QUE EXISTE: `NoiseInterpolator.compute` cuesta, en el camino `fillingCell=true`, un
// `Mth.lerp3` = 7 lerps + 3 divisiones por punto. El mixin `NoiseChunkVectorFillMixin` (flag
// `fill.vector`, default ON) hoistea A/B y deja 1 lerp por punto, PERO solo cuando
// `fillAllDirectly` recibe un `NoiseInterpolator` como RAIZ.
//
// En el camino que DOMINA (`CacheAllInCell.fillArray` llamado desde `selectCellYZ`) la raiz es el
// ARBOL COMPLETO (`add(finalDensity, Beardifier)`), no un interpolador => ese mixin devuelve
// temprano y el `lerp3` sigue vivo. Este contador decide cual de las dos cosas es cierta, que es
// lo que separa "el 31,4% de selectCellYZ es el lerp3" de "es el esqueleto del arbol" (^o^)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import team.visceral.organellium.worldgen.fastnoise.OrganelliumNoiseFillDispatcher;

@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
public abstract class NoiseInterpolatorComputeCountMixin {

    @Inject(method = "compute", at = @At("HEAD"))
    private void organellium$countCompute(DensityFunction.FunctionContext ctx,
                                          CallbackInfoReturnable<Double> cir) {
        OrganelliumNoiseFillDispatcher.noteInterpCompute();
    }
}
