package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;

/**
 * Port of Minecraft's {@code PerlinNoise} (1.21.1) — octave-combined 3D Perlin
 * noise (the base of {@link NormalNoise}).
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>constructor: levels are built in REVERSE order ({@code size-1 .. 0});
 *       a zero amplitude consumes {@code consumeCount(262)} to keep RNG parity
 *       (3 nextDouble offsets + 256 nextInt shuffle of an ImprovedNoise)</li>
 *   <li>{@code firstOctaveZero}: levels seeded from
 *       {@code random.forkPositional().withSeed("octave_"+octave)}</li>
 *   <li>{@code freqInitial = 2^-firstOctave}, {@code ampInitial = 2^(size-1)/(2^size-1)}</li>
 *   <li>{@code sample}: {@code sum += noise.sample(wrap(x*freq+ox), wrap(y*freq+oy),
 *       wrap(z*freq+oz), freqX, freqY) * amp; freq/=2; amp*=2}</li>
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
    private final double ampInitial;
    private final double freqInitial;
    private final double value;

    PerlinNoise(XoroshiroRandomSource random, int firstOctave, double[] amplitudes, boolean firstOctaveZero) {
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
                if (amplitudes[i] != 0.0) {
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
        this.freqInitial = Math.pow(2.0, -firstOctave);
        this.ampInitial = Math.pow(2.0, size - 1) / (Math.pow(2.0, size) - 1.0);
        this.value = wrap(this.sample(0.0, 0.0, 0.0, 0.0, 0.0, false));
    }

    public static PerlinNoise create(XoroshiroRandomSource random, int firstOctave, double... amplitudes) {
        return new PerlinNoise(random, firstOctave, amplitudes, false);
    }

    public static PerlinNoise createFirstOctaveZero(XoroshiroRandomSource random, int firstOctave, double... amplitudes) {
        return new PerlinNoise(random, firstOctave, amplitudes, true);
    }

    /** MC {@code getValue()} — cached {@code wrap(sample(0,0,0))}. */
    public double getValue() {
        return value;
    }

    /** MC {@code sample(double,double,double)}. */
    public double sample(double x, double y, double z) {
        return sample(x, y, z, 0.0, 0.0, false);
    }

    /** MC {@code sample(x,y,z,freqX,freqY,useHeightMap)}. */
    public double sample(double x, double y, double z, double freqX, double freqY, boolean useHeightMap) {
        double sum = 0.0;
        double freq = freqInitial;
        double amp = ampInitial;
        for (ImprovedNoise noise : noiseLevels) {
            if (noise != null) {
                double ox = useHeightMap ? noise.offsetX : 0.0;
                double oy = useHeightMap ? noise.offsetY : 0.0;
                double oz = useHeightMap ? noise.offsetZ : 0.0;
                sum += noise.sample(wrap(x * freq + ox), wrap(y * freq + oy), wrap(z * freq + oz),
                        freqX, freqY) * amp;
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
