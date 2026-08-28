// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.server;

import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import net.minecraft.world.level.levelgen.synth.PerlinNoise;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.impl.server.noise.opensimplex.OpenSimplex2NormalNoise;

/**
 * [DELTA] W-OpenSimplex: reemplaza PerlinNoise/ImprovedNoise por OpenSimplex2S en TODA la noise router.
 *
 * <p>Cuando el flag está activo (default ON), cada {@link NormalNoise} instancia construida
 * delega su {@code getValue} a un {@link OpenSimplex2NormalNoise} que preserva la estructura
 * de octavas (mismas frecuencias/amplitudes) pero usa OpenSimplex2S como ruido base
 * (sin artefactos de grid, mejor isotropía, calidad visual superior).
 *
 * <p>Kill switch: {@code -Dorganellium.terrain.opensimplex=false} para desactivar.
 * También configurable vía organellium-mixins.properties → mixin.features.server=false.
 */
@Mixin(NormalNoise.class)
public class NormalNoiseMixin {

    @Unique
    private static final boolean ORGANELLIUM_OPENSIMPLEX = Boolean.getBoolean("organellium.terrain.opensimplex");

    /** Captura el RandomSource original ANTES de que PerlinNoise lo consuma en el constructor. */
    @Unique
    private static final ThreadLocal<RandomSource> organellium$capturedRandom = new ThreadLocal<>();

    /** Delegate OpenSimplex2 — creado una vez por NormalNoise, reutilizado en cada getValue. */
    @Unique
    private OpenSimplex2NormalNoise organellium$delegate;

    @Shadow @Final private PerlinNoise first;
    @Shadow @Final private PerlinNoise second;
    @Shadow @Final private double valueFactor;
    @Shadow @Final private double maxValue;

    @Inject(method = "<init>", at = @At("HEAD"))
    private static void organellium$captureRandom(RandomSource random, NormalNoise.NoiseParameters params, boolean normalize, CallbackInfo ci) {
        if (ORGANELLIUM_OPENSIMPLEX) {
            organellium$capturedRandom.set(random);
        }
    }

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$init(RandomSource random, NormalNoise.NoiseParameters params, boolean normalize, CallbackInfo ci) {
        if (ORGANELLIUM_OPENSIMPLEX) {
            RandomSource captured = organellium$capturedRandom.get();
            organellium$capturedRandom.remove();
            if (captured != null) {
                this.organellium$delegate = new OpenSimplex2NormalNoise(captured, params, normalize);
            }
        }
    }

    /**
     * @author Organellium — OpenSimplex2S noise replacement
     * @reason Reemplaza PerlinNoise por OpenSimplex2S manteniendo la misma estructura de octavas.
     */
    @Overwrite
    public double getValue(double x, double y, double z) {
        if (ORGANELLIUM_OPENSIMPLEX && this.organellium$delegate != null) {
            return this.organellium$delegate.getValue(x, y, z);
        }
        // Vanilla fallback
        double d0 = x * 1.0181268882175227;
        double d1 = y * 1.0181268882175227;
        double d2 = z * 1.0181268882175227;
        return (this.first.getValue(x, y, z) + this.second.getValue(d0, d1, d2)) * this.valueFactor;
    }

    /**
     * @author Organellium — OpenSimplex2S noise replacement
     * @reason maxValue del delegate OpenSimplex2 (consistente con el noise reemplazado).
     */
    @Overwrite
    public double maxValue() {
        if (ORGANELLIUM_OPENSIMPLEX && this.organellium$delegate != null) {
            return this.organellium$delegate.maxValue();
        }
        return this.maxValue;
    }
}
