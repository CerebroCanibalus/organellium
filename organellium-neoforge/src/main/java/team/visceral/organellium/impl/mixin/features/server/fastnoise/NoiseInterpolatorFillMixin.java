// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.gpu.OrganelliumGpuCornerCache;

/**
 * [DELTA] W-GPU G3c-wire: sirve las esquinas del interpolador desde la cache GPU.
 *
 * <p>Target: {@code NoiseChunk$NoiseInterpolator.fillArray(double[], ContextProvider)}.
 * Vanilla llama este metodo desde {@code fillSlice} para calcular TODAS las esquinas
 * de celda del chunk (el hot path del NOISE phase). Si el driver GPU tiene la tabla,
 * llenamos el array bit-exacto y cancelamos; si no, vanilla corre intacto.
 *
 * <p>NO intercepa el caso fillingCell (muestreo trilerp per-bloque): ese camino
 * usa los slices ya servidos y debe seguir siendo 100% vanilla.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
public abstract class NoiseInterpolatorFillMixin {

    @Inject(
            method = "fillArray([DLnet/minecraft/world/level/levelgen/DensityFunction$ContextProvider;)V",
            at = @At("HEAD"),
            cancellable = true
    )
    private void organellium$gpuCornerFill(double[] array,
                                           DensityFunction.ContextProvider provider,
                                           CallbackInfo ci) {
        if (array != null && OrganelliumGpuCornerCache.tryFillCorners(this, array, provider)) {
            ci.cancel();
        }
    }
}
