// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.noise.opensimplex;

import it.unimi.dsi.fastutil.doubles.DoubleList;
import it.unimi.dsi.fastutil.doubles.DoubleListIterator;

/**
 * Reemplazo de {@code PerlinNoise} que usa OpenSimplex2S (variante S, tipo 2014 OpenSimplex)
 * como ruido base en lugar de {@code ImprovedNoise}.
 *
 * <p>Preserva la estructura de octavas de MC (frecuencia 2^(firstOctave+i), amplitudes por octava)
 * para mantener la FORMA del terreno; solo cambia el carácter del ruido (sin artefactos de grid).
 *
 * <p>OpenSimplex2S es stateless (toma el seed por llamada), así que no almacenamos ImprovedNoise[];
 * derivamos un seed por octava determinísticamente a partir del seed base.
 *
 * <p>Dominio público (CC0) — K.jpg's OpenSimplex2. Extraído de github.com/KdotJPG/OpenSimplex2.
 */
public class OpenSimplex2PerlinNoise {
    private final int firstOctave;
    private final DoubleList amplitudes;
    private final double maxValue;
    private final long baseSeed;

    public OpenSimplex2PerlinNoise(long seed, int firstOctave, DoubleList amplitudes) {
        this.baseSeed = seed;
        this.firstOctave = firstOctave;
        this.amplitudes = amplitudes;
        double max = 0.0;
        for (int i = 0; i < amplitudes.size(); i++) {
            max += Math.abs(amplitudes.getDouble(i));
        }
        this.maxValue = max;
    }

    public double getValue(double x, double y, double z) {
        double value = 0.0;
        double freq = Math.pow(2.0, this.firstOctave);
        for (int i = 0; i < this.amplitudes.size(); i++) {
            double amp = this.amplitudes.getDouble(i);
            if (amp != 0.0) {
                long octaveSeed = this.baseSeed + 1013904223L * (long) (this.firstOctave + i);
                double n = OpenSimplex2S.noise3_ImproveXY(octaveSeed, x * freq, y * freq, z * freq);
                value += amp * n;
            }
            freq *= 2.0;
        }
        return value;
    }

    public double maxValue() {
        return this.maxValue;
    }
}
