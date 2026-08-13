package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.XoroshiroRandomSource;

import java.util.ArrayList;
import java.util.List;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Port of Minecraft's {@code PerlinSimplexNoise} (1.21.1) — octave-combined
 * simplex noise.
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>constructor: one {@link SimplexNoise} per octave (skipping absent
 *       octaves leaves null slots), from a sorted octave set</li>
 *   <li>{@code sample(x,z,useHeightMap)}: frequency starts at 1.0, amplitude
 *       at 1.0; per octave {@code sum += noise.sample(x*freq + (useHeightMap ?
 *       noise.offsetX : 0), z*freq + (useHeightMap ? noise.offsetZ : 0)) * amp;
 *       freq /= 2; amp *= 2}</li>
 * </ul>
 */
// [DELTA] — F8.1: PerlinSimplexNoise de MC portado (octavas).
public final class PerlinSimplexNoise {

    private final SimplexNoise[] noiseLevels;

    public PerlinSimplexNoise(XoroshiroRandomSource random, SortedSet<Integer> octaves) {
        this.noiseLevels = new SimplexNoise[Math.max(octaves.size(), 1)];
        if (octaves.isEmpty()) {
            // MC creates a single level even for empty octave sets.
            this.noiseLevels[0] = new SimplexNoise(random);
        } else {
            int i = 0;
            for (int octave : octaves) {
                this.noiseLevels[i++] = new SimplexNoise(random);
            }
        }
    }

    /** Convenience: create from a first octave + count (like MC's list constructor). */
    public static PerlinSimplexNoise create(XoroshiroRandomSource random, int firstOctave, int count) {
        SortedSet<Integer> octaves = new TreeSet<>();
        for (int i = firstOctave; i < firstOctave + count; i++) {
            octaves.add(i);
        }
        return new PerlinSimplexNoise(random, octaves);
    }

    /** MC {@code sample(double,double,boolean)}. */
    public double sample(double x, double z, boolean useHeightMap) {
        double sum = 0.0;
        double freq = 1.0;
        double amp = 1.0;
        for (SimplexNoise noise : noiseLevels) {
            if (noise != null) {
                double ox = useHeightMap ? noise.offsetX() : 0.0;
                double oz = useHeightMap ? noise.offsetZ() : 0.0;
                sum += noise.sample(x * freq + ox, z * freq + oz) * amp;
            }
            freq /= 2.0;
            amp *= 2.0;
        }
        return sum;
    }

    /** List of non-null noise levels (for tests/telemetry). */
    public List<SimplexNoise> levels() {
        List<SimplexNoise> list = new ArrayList<>();
        for (SimplexNoise n : noiseLevels) {
            if (n != null) {
                list.add(n);
            }
        }
        return list;
    }
}
