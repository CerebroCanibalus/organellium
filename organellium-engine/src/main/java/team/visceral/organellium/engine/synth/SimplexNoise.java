package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.XoroshiroRandomSource;

/**
 * Port of Minecraft's {@code SimplexNoise} (1.21.1) — 2D simplex noise with
 * MC's exact constants (verified against bytecode 2026-08-12):
 * skew {@code 0.5*(sqrt(3)-1)}, unskew {@code 0.16666666666666666} (1/6 —
 * MC's variant, NOT the theoretical {@code (3-sqrt(3))/6}), 16-gradient
 * table, permutation via an internal {@link ImprovedNoise}, output scaled
 * by 70.0.
 */
// [DELTA] — F8.1: SimplexNoise 2D de MC portado.
public final class SimplexNoise {

    private static final double SQRT_3 = Math.sqrt(3.0);
    private static final double F2 = 0.5 * (SQRT_3 - 1.0);
    private static final double G2 = 0.16666666666666666;
    private static final double NORM = 70.0;

    private static final int[][] GRADIENT = new int[][]{
            {1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0},
            {1, 0, 1}, {-1, 0, 1}, {1, 0, -1}, {-1, 0, -1},
            {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1},
            {1, 1, 0}, {0, -1, 1}, {-1, 1, 0}, {0, -1, -1}
    };

    private final ImprovedNoise noise;
    private final double offsetX;
    private final double offsetZ;

    public SimplexNoise(XoroshiroRandomSource random) {
        this.offsetX = random.nextDouble() * 256.0;
        this.offsetZ = random.nextDouble() * 256.0;
        this.noise = new ImprovedNoise(random);
    }

    public double offsetX() {
        return offsetX;
    }

    public double offsetZ() {
        return offsetZ;
    }

    /** MC {@code sample(double,double)} — 2D simplex. */
    public double sample(double x, double y) {
        double d = (x + y) * F2;
        int i = floor(x + d);
        int j = floor(y + d);
        double d1 = (double) (i + j) * G2;
        double d2 = i - d1;
        double d3 = j - d1;
        double d4 = x - d2;
        double d5 = y - d3;
        int k;
        int l;
        if (d4 > d5) {
            k = 1;
            l = 0;
        } else {
            k = 0;
            l = 1;
        }
        double d8 = d4 - k + G2;
        double d9 = d5 - l + G2;
        double d10 = d4 - 1.0 + 2.0 * G2;
        double d11 = d5 - 1.0 + 2.0 * G2;
        int i1 = i & 255;
        int j1 = j & 255;
        int k1 = noise.permMod(i1 + noise.permMod(j1));
        int l1 = noise.permMod(i1 + k + noise.permMod(j1 + l));
        int i2 = noise.permMod(i1 + 1 + noise.permMod(j1 + 1));
        double d12 = 0.5 - d4 * d4 - d5 * d5;
        double d13;
        if (d12 < 0.0) {
            d13 = 0.0;
        } else {
            d13 = d12 * d12;
            d13 = d13 * d13 * grad(GRADIENT[k1], d4, d5);
        }
        double d14 = 0.5 - d8 * d8 - d9 * d9;
        double d15;
        if (d14 < 0.0) {
            d15 = 0.0;
        } else {
            d15 = d14 * d14;
            d15 = d15 * d15 * grad(GRADIENT[l1], d8, d9);
        }
        double d16 = 0.5 - d10 * d10 - d11 * d11;
        double d17;
        if (d16 < 0.0) {
            d17 = 0.0;
        } else {
            d17 = d16 * d16;
            d17 = d17 * d17 * grad(GRADIENT[i2], d10, d11);
        }
        return NORM * (d13 + d15 + d17);
    }

    /** MC {@code grad(int[],double,double)} — 2D gradient dot. */
    static double grad(int[] gradient, double x, double y) {
        return gradient[0] * x + gradient[1] * y;
    }

    /** MC {@code grad(int[],double,double,double)} — 3D gradient dot (used by ImprovedNoise). */
    static double grad(int[] gradient, double x, double y, double z) {
        return gradient[0] * x + gradient[1] * y + gradient[2] * z;
    }

    /** Gradient table row {@code hash & 15} (package-private for ImprovedNoise). */
    static int[] gradient(int hash) {
        return GRADIENT[hash & 15];
    }

    private static int floor(double value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }
}
