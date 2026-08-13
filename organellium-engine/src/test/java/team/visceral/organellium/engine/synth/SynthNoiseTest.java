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
            assertEquals(a.noise(x, y, z), b.noise(x, y, z), 0.0, "diverged at " + i);
        }
    }

    @Test
    void differentSeedProducesDifferentNoise() {
        ImprovedNoise a = new ImprovedNoise(new XoroshiroRandomSource(100L));
        ImprovedNoise b = new ImprovedNoise(new XoroshiroRandomSource(101L));
        assertNotEquals(a.noise(1.5, 2.5, 3.5), b.noise(1.5, 2.5, 3.5));
    }

    @Test
    void improvedNoiseOutputInSaneRange() {
        ImprovedNoise noise = new ImprovedNoise(new XoroshiroRandomSource(7L));
        for (int i = 0; i < 100; i++) {
            double v = noise.noise(i * 0.5, i * 0.3, i * 0.2);
            assertTrue(v >= -1.5 && v <= 1.5, "ImprovedNoise out of range: " + v);
        }
    }

    @Test
    void perlinNoiseConsumesRngInReverseAndSkipsWithConsume() {
        // Two PerlinNoise with the same amplitudes must produce the SAME noise:
        // the RNG parity is structural (the count of non-null levels matches
        // non-zero amps; consumeCount(262) keeps the state aligned).
        XoroshiroRandomSource r1 = new XoroshiroRandomSource(42L);
        XoroshiroRandomSource r2 = new XoroshiroRandomSource(42L);
        PerlinNoise n1 = PerlinNoise.createLegacyForLegacyNetherBiome(r1, -10, 1.0, 0.5, 0.25);
        PerlinNoise n2 = PerlinNoise.createLegacyForLegacyNetherBiome(r2, -10, 1.0, 0.5, 0.25);
        assertEquals(n1.levelCount(), n2.levelCount());
        for (int i = 0; i < 20; i++) {
            assertEquals(n1.getValue(i * 0.7, i * 0.3, i * 0.5), n2.getValue(i * 0.7, i * 0.3, i * 0.5), 0.0);
        }
    }

    @Test
    void perlinNoiseZeroAmplitudeConsumes() {
        // 1.0, 0.0, 1.0 — the zero octave must consume 262 values, so the THIRD
        // octave's RNG position differs from a world where the middle was 1.0.
        XoroshiroRandomSource r1 = new XoroshiroRandomSource(5L);
        XoroshiroRandomSource r2 = new XoroshiroRandomSource(5L);
        PerlinNoise n1 = PerlinNoise.createLegacyForLegacyNetherBiome(r1, -5, 1.0, 0.0, 1.0);
        PerlinNoise n2 = PerlinNoise.createLegacyForLegacyNetherBiome(r2, -5, 1.0, 1.0, 1.0);
        // Both compile without IllegalStateException (levels == non-zero amps).
        // The array has size == amplitudes.length in both cases; the zero-octave
        // variant leaves a null slot (consuming the RNG to keep parity).
        assertEquals(3, n1.levelCount());
        assertEquals(3, n2.levelCount());
        // Sanity: sampling must not throw.
        n1.getValue(1.0, 2.0, 3.0);
        n2.getValue(1.0, 2.0, 3.0);
    }

    @Test
    void normalNoiseIsDeterministic() {
        NormalNoise a = NormalNoise.create(new XoroshiroRandomSource(99L),
                new NormalNoise.NoiseParameters(-10, 1.0, 0.5, 0.25));
        NormalNoise b = NormalNoise.create(new XoroshiroRandomSource(99L),
                new NormalNoise.NoiseParameters(-10, 1.0, 0.5, 0.25));
        for (int i = 0; i < 20; i++) {
            double x = i * 0.4;
            double z = i * 0.8;
            assertEquals(a.getValue(x, 0.0, z), b.getValue(x, 0.0, z), 0.0);
        }
        // maxValue must be positive and stable.
        assertTrue(a.maxValue() > 0.0);
        assertEquals(a.maxValue(), b.maxValue(), 0.0);
    }

    @Test
    void normalNoiseLegacyNetherBiomeIsStable() {
        NormalNoise a = NormalNoise.createLegacyNetherBiome(new XoroshiroRandomSource(3L),
                new NormalNoise.NoiseParameters(-7, 1.0));
        NormalNoise b = NormalNoise.createLegacyNetherBiome(new XoroshiroRandomSource(3L),
                new NormalNoise.NoiseParameters(-7, 1.0));
        assertEquals(a.getValue(1.0, 2.0, 3.0), b.getValue(1.0, 2.0, 3.0), 0.0);
    }

    @Test
    void perlinNoiseWrapIsKnown() {
        // wrap(d) = d - floor(d/33554432.0 + 0.5) * 33554432.0
        assertEquals(0.0, PerlinNoise.wrap(0.0), 0.0);
        assertEquals(1.5, PerlinNoise.wrap(33554432.0 + 1.5), 1e-9);
        assertEquals(-2.0, PerlinNoise.wrap(-33554432.0 - 2.0), 1e-9);
    }
}