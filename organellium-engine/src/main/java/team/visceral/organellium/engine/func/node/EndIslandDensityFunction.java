package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.Mth;
import team.visceral.organellium.engine.random.LegacyRandomSource;
import team.visceral.organellium.engine.synth.SimplexNoise;

/**
 * Port of MC's {@code DensityFunctions.EndIslandDensityFunction} (1.21.1) —
 * the End islands density (the only worldgen DF that uses
 * {@link LegacyRandomSource}).
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>constructor: {@code new LegacyRandomSource(seed)} +
 *       {@code consumeCount(17292)} + {@code new SimplexNoise(legacy)}</li>
 *   <li>{@code compute = (getHeightValue(islandNoise, blockX/8, blockZ/8)
 *       - 8.0) / 128.0}</li>
 *   <li>{@code getHeightValue}: grid of ±12 around x/2, z/2; skips points
 *       outside radius 64 (o*o+p*p > 4096); simplex value >= -0.9; distance
 *       hash {@code (abs(o)*3439 + abs(p)*147) % 13 + 9}; max of clamped
 *       {@code 100 - sqrt(r*r+s*s)*q}</li>
 *   <li>min/max = -0.84375 / 0.5625</li>
 * </ul>
 */
// [DELTA] — F8.1: EndIslandDensityFunction del AST de DFs.
public final class EndIslandDensityFunction implements DensityFunction.SimpleFunction {

    private static final float ISLAND_THRESHOLD = -0.9f;

    private final SimplexNoise islandNoise;

    public EndIslandDensityFunction(long seed) {
        LegacyRandomSource random = new LegacyRandomSource(seed);
        random.consumeCount(17292);
        this.islandNoise = new SimplexNoise(random);
    }

    private static float getHeightValue(SimplexNoise islandNoise, int x, int z) {
        int i = x / 2;
        int j = z / 2;
        int k = x % 2;
        int l = z % 2;
        float f = 100.0F - Mth.sqrt((float) (x * x + z * z)) * 8.0F;
        f = Mth.clamp(f, -100.0F, 80.0F);
        for (int m = -12; m <= 12; m++) {
            for (int n = -12; n <= 12; n++) {
                long o = (long) (i + m);
                long p = (long) (j + n);
                if (o * o + p * p > 4096L) {
                    continue;
                }
                double d = islandNoise.getValue((double) o, (double) p);
                if (d < (double) ISLAND_THRESHOLD) {
                    continue;
                }
                float e = Mth.abs((float) o) * 3439.0F + Mth.abs((float) p) * 147.0F;
                float q = (float) ((double) e % 13.0D) + 9.0F;
                float r = (float) (k - m * 2);
                float s = (float) (l - n * 2);
                float t = 100.0F - Mth.sqrt(r * r + s * s) * q;
                t = Mth.clamp(t, -100.0F, 80.0F);
                f = Math.max(f, t);
            }
        }
        return f;
    }

    @Override
    public double compute(FunctionContext context) {
        float f = getHeightValue(islandNoise, context.blockX() / 8, context.blockZ() / 8);
        return (double) (f - 8.0F) / 128.0D;
    }

    @Override
    public double minValue() {
        return -0.84375;
    }

    @Override
    public double maxValue() {
        return 0.5625;
    }
}
