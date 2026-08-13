package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.RandomSource;

/**
 * Port of Minecraft's {@code PerlinNoise} (1.21.1) — octave-combined 3D Perlin
 * noise (the base of {@link NormalNoise}).
 *
 * <p>Verified against bytecode (2026-08-12 — v2, CORRECTED after the first
 * port):</p>
 * <ul>
 *   <li>{@code create(random, octave, amps)} — {@code firstOctaveZero=true}:
 *       levels seeded from {@code random.forkPositional().withSeed("octave_"+n)}</li>
 *   <li>{@code createLegacyForLegacyNetherBiome(random, octave, amps)} —
 *       {@code firstOctaveZero=false}: levels built in REVERSE order
 *       ({@code size-1 .. 0}); a zero amplitude consumes
 *       {@code skipOctave() = consumeCount(262)} to keep RNG parity</li>
 *   <li>{@code lowestFreqInputFactor = 2^-firstOctave},
 *       {@code lowestFreqValueFactor = 2^(size-1)/(2^size-1)}</li>
 *   <li>{@code maxValue = edgeValue(2.0)} = {@code sum(amplitudes[i]*2.0*amp)}
 *       with {@code amp/=2} per level</li>
 *   <li>{@code getValue(x,y,z,freqX,freqY,useHeightMap)}:
 *       {@code y' = useHeightMap ? -noise.yo : wrap(y*freq)};
 *       {@code noise.noise(wrap(x*freq), y', wrap(z*freq), freqX*freq, freqY*freq)}
 *       (the ImprovedNoise adds its own offsets; the freq params are scaled
 *       by the current octave frequency)</li>
 *   <li>{@code wrap(d) = d - floor(d/33554432.0 + 0.5) * 33554432.0} (2^25 wrap)</li>
 * </ul>
 */
// [DELTA] — F8.1: PerlinNoise de MC portado (octavas de ImprovedNoise).
public final class PerlinNoise {

    private static final double WRAP = 33554432.0;
    private static final int CONSUME_IMPROVED_NOISE = 262;

    private final ImprovedNoise[] noiseLevels;
    private final int firstOctave;
    private final double[] amplitudes;
    private final double lowestFreqValueFactor;
    private final double lowestFreqInputFactor;
    private final double maxValue;

    PerlinNoise(RandomSource random, int firstOctave, double[] amplitudes, boolean firstOctaveZero) {
        this.firstOctave = firstOctave;
        this.amplitudes = amplitudes;
        int size = Math.max(amplitudes.length, 1);
        this.noiseLevels = new ImprovedNoise[size];
        if (firstOctaveZero) {
            PositionalRandomFactory factory = random.forkPositional();
            int octave = firstOctave;
            for (int i = 0; i < size; i++) {
                if (amplitudes[i] != 0.0) {
                    this.noiseLevels[i] = new ImprovedNoise(factory.withSeed("octave_" + octave));
                }
                octave++;
            }
        } else {
            for (int i = size - 1; i >= 0; i--) {
                if (i < size && amplitudes[i] != 0.0) {
                    this.noiseLevels[i] = new ImprovedNoise(random);
                } else {
                    random.consumeCount(CONSUME_IMPROVED_NOISE);
                }
            }
        }
        int nonNull = 0;
        int nonZero = 0;
        for (ImprovedNoise n : noiseLevels) {
            if (n != null) {
                nonNull++;
            }
        }
        for (double a : amplitudes) {
            if (a != 0.0) {
                nonZero++;
            }
        }
        if (nonNull != nonZero) {
            throw new IllegalStateException("Failed to create correct number of noise levels for given non-zero amplitudes");
        }
        if (firstOctave >= size - 1) {
            throw new IllegalArgumentException("Positive octaves are temporarily disabled");
        }
        this.lowestFreqInputFactor = Math.pow(2.0, -firstOctave);
        this.lowestFreqValueFactor = Math.pow(2.0, size - 1) / (Math.pow(2.0, size) - 1.0);
        this.maxValue = edgeValue(2.0);
    }

    /** MC {@code create} — {@code firstOctaveZero=true} (seeds per octave). */
    public static PerlinNoise create(RandomSource random, int firstOctave, double... amplitudes) {
        return new PerlinNoise(random, firstOctave, amplitudes, true);
    }

    /** MC {@code createLegacyForLegacyNetherBiome} — {@code firstOctaveZero=false}
     *  (reverse build + skipOctave; the normal worldgen mode). */
    public static PerlinNoise createLegacyForLegacyNetherBiome(RandomSource random, int firstOctave, double... amplitudes) {
        return new PerlinNoise(random, firstOctave, amplitudes, false);
    }

    /** MC {@code maxValue()} — {@code edgeValue(2.0)}. */
    public double maxValue() {
        return maxValue;
    }

    /** MC {@code edgeValue(double)} — amplitude-weighted sum (the max bound). */
    private double edgeValue(double d) {
        double e = 0.0;
        double amp = lowestFreqValueFactor;
        for (int i = 0; i < noiseLevels.length; i++) {
            if (noiseLevels[i] != null) {
                e += amplitudes[i] * d * amp;
            }
            amp /= 2.0;
        }
        return e;
    }

    /** MC {@code getValue(double,double,double)}. */
    public double getValue(double x, double y, double z) {
        return getValue(x, y, z, 0.0, 0.0, false);
    }

    /** MC {@code getValue(x,y,z,freqX,freqY,useHeightMap)} — the exact
     *  octave loop (wrap before offsets; freq params scaled per octave). */
    public double getValue(double x, double y, double z, double freqX, double freqY, boolean useHeightMap) {
        double sum = 0.0;
        double freq = lowestFreqInputFactor;
        double amp = lowestFreqValueFactor;
        for (int i = 0; i < noiseLevels.length; i++) {
            ImprovedNoise noise = noiseLevels[i];
            if (noise != null) {
                double y2 = useHeightMap ? -noise.offsetY : wrap(y * freq);
                double value = noise.noise(wrap(x * freq), y2, wrap(z * freq), freqX * freq, freqY * freq);
                sum += amplitudes[i] * value * amp;
            }
            freq /= 2.0;
            amp *= 2.0;
        }
        return sum;
    }

    static double wrap(double d) {
        return d - Math.floor(d / WRAP + 0.5) * WRAP;
    }

    public int firstOctave() {
        return firstOctave;
    }

    public int levelCount() {
        return noiseLevels.length;
    }
}