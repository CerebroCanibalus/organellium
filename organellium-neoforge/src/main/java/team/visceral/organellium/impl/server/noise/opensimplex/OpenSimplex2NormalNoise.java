// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.noise.opensimplex;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.doubles.DoubleListIterator;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.synth.NormalNoise;

/**
 * Reemplazo de {@code NormalNoise} que usa OpenSimplex2S en lugar de PerlinNoise/ImprovedNoise.
 *
 * <p>No implementa {@code DensityFunction} — es un simple POJO delegado por {@code NormalNoiseMixin}.
 * Preserva la estructura exacta de NormalNoise: first/second octavas + valueFactor + INPUT_FACTOR,
 * solo cambia el ruido base (OpenSimplex2S vs ImprovedNoise, sin artefactos de grid).
 *
 * <p>Dominio público (CC0) — K.jpg's OpenSimplex2. Extraído de github.com/KdotJPG/OpenSimplex2.
 */
public class OpenSimplex2NormalNoise {
    private final OpenSimplex2PerlinNoise first;
    private final OpenSimplex2PerlinNoise second;
    private final double valueFactor;
    private final double maxValue;

    public OpenSimplex2NormalNoise(RandomSource random, NormalNoise.NoiseParameters params, boolean normalize) {
        int i = params.firstOctave();
        DoubleList amps = params.amplitudes();
        long seed = random.nextLong();
        this.first = new OpenSimplex2PerlinNoise(seed, i, amps);
        this.second = new OpenSimplex2PerlinNoise(seed ^ 0x9E3779B97F4A7C15L, i, amps);
        int j = Integer.MAX_VALUE;
        int k = Integer.MIN_VALUE;
        DoubleListIterator it = amps.iterator();
        while (it.hasNext()) {
            int l = it.nextIndex();
            double d0 = it.nextDouble();
            if (d0 != 0.0) {
                j = Math.min(j, l);
                k = Math.max(k, l);
            }
        }
        this.valueFactor = 0.16666666666666666 / expectedDeviation(k - j);
        this.maxValue = (this.first.maxValue() + this.second.maxValue()) * this.valueFactor;
    }

    public double getValue(double x, double y, double z) {
        double d0 = x * 1.0181268882175227;
        double d1 = y * 1.0181268882175227;
        double d2 = z * 1.0181268882175227;
        return (this.first.getValue(x, y, z) + this.second.getValue(d0, d1, d2)) * this.valueFactor;
    }

    public double maxValue() {
        return this.maxValue;
    }

    private static double expectedDeviation(int octaves) {
        return 0.1 * (1.0 + 1.0 / (double) (octaves + 1));
    }
}
