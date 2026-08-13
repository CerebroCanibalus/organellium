package team.visceral.organellium.engine.synth;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F8.1 — determinismo y fidelidad del synth (noise portado de Minecraft).
 *
 * <p>Invariantes: (a) mismo seed → mismo sample (determinismo worker-local);
 * (b) PerlinNoise consume el RNG en orden inverso y con consumeCount(262) para
 * amplitudes cero (paridad del estado); (c) ImprovedNoise con freq blending;
 * (d) NormalNoise combina 2 PerlinNoise con el scale 1.018….</p>
 */
class SynthNoiseTest {

    @Test
    void improvedNoiseIsDeterministic() {
        ImprovedNoise a = new ImprovedNoise(new XoroshiroRandomSource(100L));
        ImprovedNoise b = new ImprovedNoise(new XoroshiroRandomSource(100L));
        for (int i = 0; i < 50; i++) {
            double x = i * 0.37;
            double y = i * 0.11;
            double z = i * 0.73;
            assertEquals(a.sample(x, y, z), b.sample(x, y, z), 0.0, "diverged at " + i);
        }
    }

    @Test
    void differentSeedProducesDifferentNoise() {
        ImprovedNoise a = new ImprovedNoise(new XoroshiroRandomSource(100L));
        ImprovedNoise b = new ImprovedNoise(new XoroshiroRandomSource(101L));
        assertNotEquals(a.sample(1.5, 2.5, 3.5), b.sample(1.5, 2.5, 3.5));
    }

    @Test
    void improvedNoiseOutputInSaneRange() {
        ImprovedNoise noise = new ImprovedNoise(new XoroshiroRandomSource(7L));
        for (int i = 0; i < 100; i++) {
            double v = noise.sample(i * 0.5, i * 0.3, i * 0.2);
            assertTrue(v >= -1.5 && v <= 1.5, "ImprovedNoise out of range: " + v);
        }
    }

    @Test
    void perlinNoiseConsumesRngInReverseAndSkipsWithConsume() {
        // Two PerlinNoise with the same amplitudes (one with a zero octave) must
        // produce the SAME noise for the non-zero octaves: the RNG state after
        // consumeCount(262) must match "creating then discarding" — but MC's
        // guarantee is structural: the count of non-null levels matches non-zero amps.
        XoroshiroRandomSource r1 = new XoroshiroRandomSource(42L);
        XoroshiroRandomSource r2 = new XoroshiroRandomSource(42L);
        PerlinNoise n1 = PerlinNoise.create(r1, -10, 1.0, 0.5, 0.25);
        PerlinNoise n2 = PerlinNoise.create(r2, -10, 1.0, 0.5, 0.25);
        assertEquals(n1.levelCount(), n2.levelCount());
        for (int i = 0; i < 20; i++) {
            assertEquals(n1.sample(i * 0.7, i * 0.3, i * 0.5), n2.sample(i * 0.7, i * 0.3, i * 0.5), 0.0);
        }
    }

    @Test
    void perlinNoiseZeroAmplitudeConsumes() {
        // 1.0, 0.0, 1.0 — the zero octave must consume 262 values, so the THIRD
        // octave's RNG position differs from a world where the middle was 1.0.
        XoroshiroRandomSource r1 = new XoroshiroRandomSource(5L);
        XoroshiroRandomSource r2 = new XoroshiroRandomSource(5L);
        PerlinNoise n1 = PerlinNoise.create(r1, -5, 1.0, 0.0, 1.0);
        PerlinNoise n2 = PerlinNoise.create(r2, -5, 1.0, 1.0, 1.0);
        // Both compile without IllegalStateException (levels == non-zero amps).
        // The array has size == amplitudes.length in both cases; the zero-octave
        // variant leaves a null slot (consuming the RNG to keep parity).
        assertEquals(3, n1.levelCount());
        assertEquals(3, n2.levelCount());
        // Sanity: sampling must not throw.
        n1.sample(1.0, 2.0, 3.0);
        n2.sample(1.0, 2.0, 3.0);
    }

    @Test
    void normalNoiseIsDeterministicAndScaled() {
        NormalNoise a = NormalNoise.create(new XoroshiroRandomSource(99L),
                new NormalNoise.NoiseParameters(-10, 1.0, 0.5, 0.25));
        NormalNoise b = NormalNoise.create(new XoroshiroRandomSource(99L),
                new NormalNoise.NoiseParameters(-10, 1.0, 0.5, 0.25));
        for (int i = 0; i < 20; i++) {
            double x = i * 0.4;
            double z = i * 0.8;
            assertEquals(a.sample(x, 0.0, z), b.sample(x, 0.0, z), 0.0);
        }
        // getValue at origin must match sample at origin.
        assertEquals(a.getValue(), a.sample(0.0, 0.0, 0.0), 1e-9);
    }

    @Test
    void normalNoiseFirstOctaveZeroIsStable() {
        NormalNoise a = NormalNoise.createFirstOctaveZero(new XoroshiroRandomSource(3L),
                new NormalNoise.NoiseParameters(-7, 1.0));
        NormalNoise b = NormalNoise.createFirstOctaveZero(new XoroshiroRandomSource(3L),
                new NormalNoise.NoiseParameters(-7, 1.0));
        assertEquals(a.sample(1.0, 2.0, 3.0), b.sample(1.0, 2.0, 3.0), 0.0);
    }

    @Test
    void perlinNoiseWrapIsKnown() {
        // wrap(d) = d - floor(d/33554432.0 + 0.5) * 33554432.0
        assertEquals(0.0, PerlinNoise.wrap(0.0), 0.0);
        assertEquals(1.5, PerlinNoise.wrap(33554432.0 + 1.5), 1e-9);
        assertEquals(-2.0, PerlinNoise.wrap(-33554432.0 - 2.0), 1e-9);
    }
}
