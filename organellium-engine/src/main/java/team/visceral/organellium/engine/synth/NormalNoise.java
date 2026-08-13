package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.XoroshiroRandomSource;

import java.util.List;

/**
 * Port of Minecraft's {@code NormalNoise} (1.21.1) — two {@link PerlinNoise}
 * octave fields summed (one unscaled, one scaled by 1.0181268882175227) times
 * an amplitude; the base primitive of worldgen noise fields.
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>{@code NoiseParameters}: firstOctave + amplitudes</li>
 *   <li>constructor creates the SAME octaves for both PerlinNoise fields</li>
 *   <li>{@code amplitude = 0.16666666666666666 / (0.1*(1+1/(maxOctave-minOctave+1)))}</li>
 *   <li>{@code valueAtOrigin = (noise1.getValue() + noise2.getValue()) * amplitude}</li>
 *   <li>{@code sample(x,y,z) = (noise1.sample(x,y,z) + noise2.sample(x*S, y*S, z*S)) * amplitude}
 *       with {@code S = 1.0181268882175227}</li>
 * </ul>
 */
// [DELTA] — F8.1: NormalNoise de MC portado (primitiva base de worldgen).
public final class NormalNoise {

    private static final double SCALE = 1.0181268882175227;
    private static final double NORM_DIVISOR = 0.16666666666666666;

    private final PerlinNoise noise1;
    private final PerlinNoise noise2;
    private final double amplitude;
    private final double valueAtOrigin;
    private final NoiseParameters params;

    private NormalNoise(XoroshiroRandomSource random, NoiseParameters params, boolean firstOctaveZero) {
        this.params = params;
        int first = params.firstOctave();
        double[] amps = params.amplitudeArray();
        if (firstOctaveZero) {
            this.noise1 = PerlinNoise.createFirstOctaveZero(random, first, amps);
            this.noise2 = PerlinNoise.createFirstOctaveZero(random, first, amps);
        } else {
            this.noise1 = PerlinNoise.create(random, first, amps);
            this.noise2 = PerlinNoise.create(random, first, amps);
        }
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (double d : amps) {
            int i = (int) d;
            if (i < min) {
                min = i;
            }
            if (i > max) {
                max = i;
            }
        }
        this.amplitude = NORM_DIVISOR / amplitudeForOctave(max - min);
        this.valueAtOrigin = (this.noise1.getValue() + this.noise2.getValue()) * this.amplitude;
    }

    public static NormalNoise create(XoroshiroRandomSource random, NoiseParameters params) {
        return new NormalNoise(random, params, false);
    }

    public static NormalNoise createFirstOctaveZero(XoroshiroRandomSource random, NoiseParameters params) {
        return new NormalNoise(random, params, true);
    }

    /** MC {@code getValue()} — cached {@code (noise1+noise2)*amplitude} at origin. */
    public double getValue() {
        return valueAtOrigin;
    }

    /** MC {@code sample(double,double,double)} — with the biome scale on all axes. */
    public double sample(double x, double y, double z) {
        return (this.noise1.sample(x, y, z) + this.noise2.sample(x * SCALE, y * SCALE, z * SCALE))
                * this.amplitude;
    }

    public double firstOctave() {
        return params.firstOctave();
    }

    /** MC {@code amplitude(int)} = {@code 0.1 * (1 + 1/(i+1))}. */
    private static double amplitudeForOctave(int i) {
        return 0.1 * (1.0 + 1.0 / (i + 1.0));
    }

    /** MC {@code NoiseParameters} — first octave + amplitudes. */
    public static final class NoiseParameters {
        private final int firstOctave;
        private final double[] amplitudes;

        public NoiseParameters(int firstOctave, List<Double> amplitudes) {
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

        public int firstOctave() {
            return firstOctave;
        }

        public double[] amplitudeArray() {
            return amplitudes;
        }
    }
}
