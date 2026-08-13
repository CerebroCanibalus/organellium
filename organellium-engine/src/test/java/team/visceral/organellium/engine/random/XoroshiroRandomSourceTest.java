package team.visceral.organellium.engine.random;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F8.1 — determinismo del RNG portado de Minecraft.
 *
 * <p>Invariantes: (a) misma seed → misma secuencia (determinismo worker-local);
 * (b) {@code forkPositional().at(x,y,z)} es puro (misma posición → mismo RNG);
 * (c) el Xoroshiro128++ step produce el vector conocido del algoritmo;
 * (d) el upgrade+mix del seed usa las constantes exactas de MC.</p>
 */
class XoroshiroRandomSourceTest {

    @Test
    void sameSeedProducesSameSequence() {
        XoroshiroRandomSource a = new XoroshiroRandomSource(12345L);
        XoroshiroRandomSource b = new XoroshiroRandomSource(12345L);
        for (int i = 0; i < 1000; i++) {
            assertEquals(a.nextLong(), b.nextLong(), "diverged at " + i);
        }
    }

    @Test
    void differentSeedProducesDifferentSequence() {
        XoroshiroRandomSource a = new XoroshiroRandomSource(12345L);
        XoroshiroRandomSource b = new XoroshiroRandomSource(54321L);
        assertNotEquals(a.nextLong(), b.nextLong());
    }

    @Test
    void xoroshiro128PlusPlusStepMatchesKnownVector() {
        // Known Xoroshiro128++ vector: state (0, 1) → first nextLong.
        Xoroshiro128PlusPlus rng = new Xoroshiro128PlusPlus(0L, 1L);
        // Long.rotateLeft(0 + 1, 17) + 0 = rotateLeft(1, 17) = 1L << 17
        assertEquals(1L << 17, rng.nextLong());
    }

    @Test
    void upgradeSeedTo128bitUsesMcConstants() {
        long[] s = RandomSupport.upgradeSeedTo128bit(0L);
        assertEquals(7640891576956012809L, s[0]); // 0L ^ 0x6A09E667F3BCC909
        assertEquals(7640891576956012809L - 7046029254386353131L, s[1]); // s[0] + golden ratio
    }

    @Test
    void positionalAtIsPureAndDeterministic() {
        XoroshiroRandomSource parent = new XoroshiroRandomSource(42L);
        PositionalRandomFactory factory = parent.forkPositional();
        XoroshiroRandomSource p1 = factory.at(10, 20, 30);
        XoroshiroRandomSource p2 = factory.at(10, 20, 30);
        assertEquals(p1.nextLong(), p2.nextLong(), "at() must be deterministic");
        XoroshiroRandomSource p3 = factory.at(11, 20, 30);
        assertNotEquals(p1.nextLong(), p3.nextLong(), "different position must differ");
    }

    @Test
    void nextIntWithinBounds() {
        XoroshiroRandomSource rng = new XoroshiroRandomSource(7L);
        for (int i = 0; i < 10000; i++) {
            int v = rng.nextInt(16);
            assertTrue(v >= 0 && v < 16, "nextInt out of bounds: " + v);
        }
    }

    @Test
    void floatDoubleGaussianInRange() {
        XoroshiroRandomSource rng = new XoroshiroRandomSource(99L);
        for (int i = 0; i < 1000; i++) {
            float f = rng.nextFloat();
            assertTrue(f >= 0.0f && f < 1.0f, "nextFloat out of range: " + f);
            double d = rng.nextDouble();
            assertTrue(d >= 0.0 && d < 1.0, "nextDouble out of range: " + d);
            double g = rng.nextGaussian();
            assertTrue(!Double.isNaN(g), "nextGaussian NaN");
        }
    }
}
