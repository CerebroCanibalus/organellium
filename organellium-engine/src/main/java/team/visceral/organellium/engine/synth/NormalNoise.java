package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.RandomSource;

/**
 * Port of Minecraft's {@code NormalNoise} (1.21.1) — two {@link PerlinNoise}
 * octave fields summed (one unscaled, one scaled by INPUT_FACTOR) times a
 * value factor; the base primitive of worldgen noise fields.
 *
 * <p>Verified against bytecode (2026-08-12 — v2, CORRECTED):</p>
 * <ul>
 *   <li>{@code create(random, params)} — {@code firstOctaveZero=true}
 *       ({@code PerlinNoise.create}, seeds per octave); this is what worldgen
 *       uses for NormalNoise</li>
 *   <li>{@code createLegacyNetherBiome(random, params)} — {@code firstOctaveZero=false}
 *       ({@code PerlinNoise.createLegacyForLegacyNetherBiome}, reverse + skip)</li>
 *   <li>{@code valueFactor = TARGET_DEVIATION / expectedDeviation(max-min)} with
 *       {@code expectedDeviation(i) = 0.1 * (1 + 1/(i+1))} (min/max = octave
 *       indices with non-zero amplitude)</li>
 *   <li>{@code maxValue = (first.maxValue() + second.maxValue()) * valueFactor}</li>
 *   <li>{@code getValue(x,y,z) = (first.getValue(x,y,z) +
 *       second.getValue(x*S, y*S, z*S)) * valueFactor} with S = INPUT_FACTOR
 *       (scale applied on ALL axes)</li>
 * </ul>
 */
// [DELTA] — F8.1: NormalNoise de MC portado (primitiva base de worldgen).
public final class NormalNoise {

    private static final double INPUT_FACTOR = 1.0181268882175227;
    private static final double TARGET_DEVIATION = 0.16666666666666666;

    private final double valueFactor;
    private final PerlinNoise first;
    private final PerlinNoise second;
    private final double maxValue;
    private final NoiseParameters parameters;

    private NormalNoise(RandomSource random, NoiseParameters params, boolean firstOctaveZero) {
        this.parameters = params;
        int first = params.firstOctave();
        double[] amps = params.amplitudeArray();
        if (firstOctaveZero) {
            this.first = PerlinNoise.create(random, first, amps);
            this.second = PerlinNoise.create(random, first, amps);
        } else {
            this.first = PerlinNoise.createLegacyForLegacyNetherBiome(random, first, amps);
            this.second = PerlinNoise.createLegacyForLegacyNetherBiome(random, first, amps);
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < amps.length; i++) {
            if (amps[i] != 0.0) {
                min = Math.min(min, i);
                max = Math.max(max, i);
            }
        }
        this.valueFactor = TARGET_DEVIATION / expectedDeviation(max - min);
        this.maxValue = (this.first.maxValue() + this.second.maxValue()) * this.valueFactor;
    }

    /** MC {@code create(random, params)} — {@code firstOctaveZero=true}. */
    public static NormalNoise create(RandomSource random, NoiseParameters params) {
        return new NormalNoise(random, params, true);
    }

    /** MC {@code createLegacyNetherBiome(random, params)} — {@code firstOctaveZero=false}. */
    public static NormalNoise createLegacyNetherBiome(RandomSource random, NoiseParameters params) {
        return new NormalNoise(random, params, false);
    }

    /** MC {@code maxValue()}. */
    public double maxValue() {
        return maxValue;
    }

    /** MC {@code getValue(double,double,double)} — with the biome scale on all axes. */
    public double getValue(double x, double y, double z) {
        double x2 = x * INPUT_FACTOR;
        double y2 = y * INPUT_FACTOR;
        double z2 = z * INPUT_FACTOR;
        return (this.first.getValue(x, y, z) + this.second.getValue(x2, y2, z2)) * this.valueFactor;
    }

    public double firstOctave() {
        return parameters.firstOctave();
    }

    /** MC {@code expectedDeviation(int)} = {@code 0.1 * (1 + 1/(i+1))}. */
    private static double expectedDeviation(int i) {
        return 0.1 * (1.0 + 1.0 / (i + 1.0));
    }

    /** MC {@code NoiseParameters} — first octave + amplitudes. */
    public static final class NoiseParameters {
        private final int firstOctave;
        private final double[] amplitudes;

        public NoiseParameters(int firstOctave, java.util.List<Double> amplitudes) {
            this.firstOctave = firstOctave;
            this.amplitudes = new double[amplitudes.size()];
            for (int i = 0; i < amplitudes.size(); i++) {
                this.amplitudes[i] = amplitudes.get(i);
            }
        }

        public NoiseParameters(int firstOctave, double first, double... rest) {
            this.firstOctave = firstOctave;
            this.amplitudes = new double[rest.length + 1];
            this.amplitudes[0] = first;
            System.arraycopy(rest, 0, this.amplitudes, 1, rest.length);
        }

        /** Convenience for tests: copy an amplitude array directly. */
        public NoiseParameters(int firstOctave, double[] amplitudes) {
            this.firstOctave = firstOctave;
            this.amplitudes = amplitudes.clone();
        }

        public int firstOctave() {
            return firstOctave;
        }

        public double[] amplitudeArray() {
            return amplitudes;
        }
    }
}