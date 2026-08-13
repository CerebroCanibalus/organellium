package team.visceral.organellium.engine.random;

/**
 * Port of Minecraft's {@code GaussianGenerator} (1.21.1) — Box-Muller with a
 * one-value cache, matching vanilla's {@code nextGaussian()} bit-exactly.
 */
// [DELTA] — F8.1: generador gaussiano de MC portado (cache de un valor).
final class GaussianGenerator {

    private final XoroshiroRandomSource random;
    private double cachedValue;
    private boolean hasCachedGaussian;

    GaussianGenerator(XoroshiroRandomSource random) {
        this.random = random;
    }

    double nextGaussian() {
        if (hasCachedGaussian) {
            hasCachedGaussian = false;
            return cachedValue;
        }
        double a;
        double b;
        double s;
        do {
            a = 2.0 * random.nextDouble() - 1.0;
            b = 2.0 * random.nextDouble() - 1.0;
            s = a * a + b * b;
        } while (s >= 1.0 || s == 0.0);
        double p = Math.sqrt(-2.0 * Math.log(s) / s);
        cachedValue = b * p;
        hasCachedGaussian = true;
        return a * p;
    }

    void reset() {
        hasCachedGaussian = false;
    }
}
