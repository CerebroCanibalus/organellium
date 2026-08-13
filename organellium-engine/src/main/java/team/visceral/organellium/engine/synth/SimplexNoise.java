package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.RandomSource;

/**
 * Port of Minecraft's {@code SimplexNoise} (1.21.1) â€” 2D simplex noise with
 * MC's exact constants (used by the End island density function and as the
 * gradient source for {@link ImprovedNoise}).
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>constructor: 2 offsets {@code nextDouble()*256.0} + Fisher-Yates
 *       shuffle with {@code nextInt(256-i)} on the 256-byte permutation
 *       (built via an inner {@link ImprovedNoise})</li>
 *   <li>skew = {@code 0.5 * (sqrt(3) - 1)}, unskew = {@code 0.16666666666666666}
 *       (the 1/6 MC variant, NOT the theoretical (3-sqrt(3))/6)</li>
 *   <li>{@code GRADIENT} = 16 int triples (3D gradients â€” the 2D sample uses
 *       components 0 and 1; the 3D dot uses all three)</li>
 *   <li>factor = 70.0, smoothStep = {@code t*t*(3-2t)}</li>
 * </ul>
 */
// [DELTA] â€” F8.1: SimplexNoise de MC portado (2D, para EndIsland).
public final class SimplexNoise {

    private static final double SKEW = 0.5 * (Math.sqrt(3.0) - 1.0);
    private static final double UNSKEW = 0.16666666666666666;
    private static final double FACTOR = 70.0;

    private static final int[][] GRADIENT = {
            {1, 1, 0}, {-1, 1, 0}, {1, -1, 0}, {-1, -1, 0},
            {1, 0, 1}, {-1, 0, 1}, {1, 0, -1}, {-1, 0, -1},
            {0, 1, 1}, {0, -1, 1}, {0, 1, -1}, {0, -1, -1},
            {1, 1, 0}, {0, -1, 1}, {-1, 1, 0}, {0, -1, -1}
    };

    private final ImprovedNoise improvedNoise;
    public final double offsetX;
    public final double offsetZ;

    public SimplexNoise(RandomSource random) {
        this.improvedNoise = new ImprovedNoise(random);
        this.offsetX = random.nextDouble() * 256.0;
        this.offsetZ = random.nextDouble() * 256.0;
    }

    /** MC {@code getValue(double,double)} â€” 2D simplex sample. */
    public double getValue(double x, double y) {
        double d = (x + y) * SKEW;
        int i = floor(x + d);
        int j = floor(y + d);
        double d2 = (double) (i + j) * UNSKEW;
        double d3 = (double) i - d2;
        double d4 = (double) j - d2;
        double d5 = x - d3;
        double d6 = y - d4;
        int k;
        int l;
        if (d5 > d6) {
            k = 1;
            l = 0;
        } else {
            k = 0;
            l = 1;
        }
        double d7 = d5 - (double) k + UNSKEW;
        double d8 = d6 - (double) l + UNSKEW;
        double d9 = d5 - 1.0 + 2.0 * UNSKEW;
        double d10 = d6 - 1.0 + 2.0 * UNSKEW;
        int i1 = i & 255;
        int j1 = j & 255;
        int k1 = this.improvedNoise.permMod(i1 + this.improvedNoise.permMod(j1));
        int l1 = this.improvedNoise.permMod(i1 + k + this.improvedNoise.permMod(j1 + l));
        int i2 = this.improvedNoise.permMod(i1 + 1 + this.improvedNoise.permMod(j1 + 1));
        double d11 = this.grad(this.improvedNoise.permMod(k1), d5, d6);
        double d12 = this.grad(this.improvedNoise.permMod(l1), d7, d8);
        double d13 = this.grad(this.improvedNoise.permMod(i2), d9, d10);
        return FACTOR * (d11 * this.smoothStep(d5) + d12 * this.smoothStep(d7) + d13 * this.smoothStep(d9));
    }

    private double grad(int hash, double x, double y) {
        return GRADIENT[hash & 15][0] * x + GRADIENT[hash & 15][1] * y;
    }

    /** MC {@code smoothStep(float)} â€” cubic Hermite {@code x*x*(3-2x)}. */
    private double smoothStep(double t) {
        return t * t * (3.0 - 2.0 * t);
    }

    /** MC {@code gradient(int)} â€” the 3D gradient triple (shared with ImprovedNoise). */
    static int[] gradient(int hash) {
        return GRADIENT[hash & 15];
    }

    /** MC {@code gradDot(int,double,double,double)} â€” 3D dot (shared with ImprovedNoise). */
    static double grad(int hash, double x, double y, double z) {
        int[] g = GRADIENT[hash & 15];
        return g[0] * x + g[1] * y + g[2] * z;
    }

    private static int floor(double value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }
}