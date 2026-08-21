package team.visceral.organellium.engine.synth;

import team.visceral.organellium.engine.random.RandomSource;

/**
 * Port of Minecraft's {@code ImprovedNoise} (1.21.1) — 3D Perlin noise with
 * MC's frequency blending on the Y axis.
 *
 * <p>Verified against bytecode (2026-08-12):</p>
 * <ul>
 *   <li>constructor: 3 offsets {@code nextDouble()*256.0} + Fisher-Yates
 *       shuffle of the 256-byte permutation with {@code nextInt(256-i)}</li>
 *   <li>{@code noise(x,y,z)} = {@code noise(x,y,z,0,0)}</li>
 *   <li>{@code noise(x,y,z,fx,fy)} — ADDS the offsets (xo/yo/zo), then the
 *       frequency blending: the Y fade uses the ORIGINAL y-fraction while
 *       gradients use the adjusted one (the 7th parameter of sampleAndLerp).</li>
 *   <li>gradient via {@link SimplexNoise#GRADIENT} table ({@code hash & 15},
 *       the 3D dot on the int triples)</li>
 *   <li>fade = {@code t*t*t*(t*(t*6-15)+10)}, final = triple lerp</li>
 * </ul>
 */
// [DELTA] — F8.1: Perlin 3D de MC portado (con freq blending en Y).
public final class ImprovedNoise {

    private final byte[] permutations;
    public final double offsetX;
    public final double offsetY;
    public final double offsetZ;

    public ImprovedNoise(RandomSource random) {
        this.offsetX = random.nextDouble() * 256.0;
        this.offsetY = random.nextDouble() * 256.0;
        this.offsetZ = random.nextDouble() * 256.0;
        this.permutations = new byte[256];
        for (int i = 0; i < 256; i++) {
            this.permutations[i] = (byte) i;
        }
        // Fisher-Yates with MC's bound (256 - i)
        for (int i = 0; i < 256; i++) {
            int j = random.nextInt(256 - i);
            byte b = this.permutations[i];
            this.permutations[i] = this.permutations[i + j];
            this.permutations[i + j] = b;
        }
    }

    /** MC {@code perm(int)} — table lookup (package-private for SimplexNoise). */
    int permMod(int i) {
        return this.permutations[i & 255] & 255;
    }

    /** MC {@code noise(double,double,double)} — delegates to the 5-arg with no blending. */
    public double noise(double x, double y, double z) {
        return noise(x, y, z, 0.0, 0.0);
    }

    /** MC {@code noise(double,double,double,double,double)} — adds offsets, then
     *  applies Y frequency blending (the Y fade uses the original y-fraction). */
    public double noise(double x, double y, double z, double freqX, double freqY) {
        double d0 = x + offsetX;
        double d1 = y + offsetY;
        double d2 = z + offsetZ;
        int i = floor(d0);
        int j = floor(d1);
        int k = floor(d2);
        double fx = d0 - i;
        double fy = d1 - j;
        double fz = d2 - k;
        double d6;
        if (freqX != 0.0) {
            double d7 = (freqY >= 0.0 && freqY < fy) ? freqY : fy;
            d6 = (double) floor(d7 / freqX + 1.0000000116860974E-7) * freqX;
        } else {
            d6 = 0.0;
        }
        return sampleAndLerp(i, j, k, fx, fy - d6, fz, fy);
    }

    /** MC inner sampleAndLerp — Perlin 3D; {@code freq} is the Y fade source (blending). */
    private double sampleAndLerp(int ix, int iy, int iz, double fx, double fy, double fz, double freq) {
        int i = permMod(ix);
        int j = permMod(ix + 1);
        int k = permMod(i + iy);
        int l = permMod(i + iy + 1);
        int i1 = permMod(j + iy);
        int j1 = permMod(j + iy + 1);
        int k1 = permMod(k + iz);
        int l1 = permMod(l + iz);
        int i2 = permMod(i1 + iz);
        int j2 = permMod(j1 + iz);
        int k2 = permMod(k1 + 1);
        int l2 = permMod(l1 + 1);
        int i3 = permMod(i2 + 1);
        int j3 = permMod(j2 + 1);

        double d0 = grad(k1, fx, fy, fz);
        double d1 = grad(l1, fx - 1.0, fy, fz);
        double d2 = grad(i2, fx, fy - 1.0, fz);
        double d3 = grad(j2, fx - 1.0, fy - 1.0, fz);
        double d4 = grad(k2, fx, fy, fz - 1.0);
        double d5 = grad(l2, fx - 1.0, fy, fz - 1.0);
        double d6 = grad(i3, fx, fy - 1.0, fz - 1.0);
        double d7 = grad(j3, fx - 1.0, fy - 1.0, fz - 1.0);

        return lerp3(fade(fx), fade(freq), fade(fz), d0, d1, d2, d3, d4, d5, d6, d7);
    }

    private static double grad(int hash, double x, double y, double z) {
        return SimplexNoise.grad(hash, x, y, z);
    }

    private static double fade(double t) {
        return t * t * t * (t * (t * 6.0 - 15.0) + 10.0);
    }

    private static double lerp3(double fx, double fy, double fz,
                                double d0, double d1, double d2, double d3,
                                double d4, double d5, double d6, double d7) {
        // NOTE: F8.4.D.8 Sprint 1.4 tried Math.fma here but it was 80% SLOWER (3.76s -> 6.93s).
        // Reason: Math.fma in this context introduces an extra intermediate (d1-d0, etc.) that
        // prevents the JIT from fusing and increases register pressure. Reverted to lerp().
        double d11 = lerp(d0, d1, fx);
        double d12 = lerp(d2, d3, fx);
        double d13 = lerp(d4, d5, fx);
        double d14 = lerp(d6, d7, fx);
        double d15 = lerp(d11, d12, fy);
        double d16 = lerp(d13, d14, fy);
        return lerp(d15, d16, fz);
    }

    private static double lerp(double a, double b, double t) {
        return a + t * (b - a);
    }

    private static int floor(double value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }
}