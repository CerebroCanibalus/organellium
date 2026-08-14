package team.visceral.organellium.engine.func;

import team.visceral.organellium.engine.func.node.Ap2;
import team.visceral.organellium.engine.func.node.BlendAlpha;
import team.visceral.organellium.engine.func.node.BlendDensity;
import team.visceral.organellium.engine.func.node.BlendOffset;
import team.visceral.organellium.engine.func.node.Clamp;
import team.visceral.organellium.engine.func.node.Constant;
import team.visceral.organellium.engine.func.node.EndIslandDensityFunction;
import team.visceral.organellium.engine.func.node.Mapped;
import team.visceral.organellium.engine.func.node.Marker;
import team.visceral.organellium.engine.func.node.Noise;
import team.visceral.organellium.engine.func.node.RangeChoice;
import team.visceral.organellium.engine.func.node.Shift;
import team.visceral.organellium.engine.func.node.ShiftA;
import team.visceral.organellium.engine.func.node.ShiftB;
import team.visceral.organellium.engine.func.node.ShiftedNoise;
import team.visceral.organellium.engine.func.node.Spline;
import team.visceral.organellium.engine.func.node.TwoArgumentSimpleFunction;
import team.visceral.organellium.engine.func.node.WeirdScaledSampler;
import team.visceral.organellium.engine.func.node.YClampedGradient;
import team.visceral.organellium.engine.func.spline.CubicSpline;
import team.visceral.organellium.engine.synth.NormalNoise;

/**
 * Port of MC's {@code DensityFunctions} (1.21.1) — the factory of density
 * function nodes. All methods verified against bytecode 2026-08-12.
 *
 * <p>Deliberately NOT ported (the bridge converts the vanilla router directly,
 * no JSON round-trip): codecs, {@code spline} (needs CubicSpline — next
 * iteration), {@code beardifier}, {@code holderHolder}.</p>
 */
// [DELTA] — F8.1: factory de DFs de MC portada.
public final class DensityFunctions {

    private DensityFunctions() {
    }

    /* ---------- markers / caches ---------- */

    public static DensityFunction interpolated(DensityFunction input) {
        return new Marker(Marker.Type.Interpolated, input);
    }

    public static DensityFunction flatCache(DensityFunction input) {
        return new Marker(Marker.Type.FlatCache, input);
    }

    public static DensityFunction cache2d(DensityFunction input) {
        return new Marker(Marker.Type.Cache2D, input);
    }

    public static DensityFunction cacheOnce(DensityFunction input) {
        return new Marker(Marker.Type.CacheOnce, input);
    }

    public static DensityFunction cacheAllInCell(DensityFunction input) {
        return new Marker(Marker.Type.CacheAllInCell, input);
    }

    /* ---------- noise ---------- */

    /** MC {@code mappedNoise(noise, xzScale, yScale, xyScale)}. */
    public static DensityFunction mappedNoise(NormalNoise.NoiseParameters noise, double xzScale, double yScale, double xyScale) {
        return mappedNoise(noise, 1.0, xzScale, yScale, xyScale);
    }

    /** MC {@code mappedNoise(noise, xzScale, yScale)}. */
    public static DensityFunction mappedNoise(NormalNoise.NoiseParameters noise, double xzScale, double yScale) {
        return mappedNoise(noise, 1.0, 1.0, xzScale, yScale);
    }

    /** MC {@code mappedNoise(noise, xzScale)}. */
    public static DensityFunction mappedNoise(NormalNoise.NoiseParameters noise, double xzScale) {
        return mappedNoise(noise, xzScale, 1.0, 1.0);
    }

    /** MC private 5-arg {@code mappedNoise(noise, xzScale, yScale, min, max)}:
     *  {@code mapFromUnitTo(new Noise(holder, xzScale, yScale), min, max)}. */
    private static DensityFunction mappedNoise(NormalNoise.NoiseParameters noise, double xzScale, double yScale, double min, double max) {
        return mapFromUnitTo(new Noise(new DensityFunction.NoiseHolder(noise), xzScale, yScale), min, max);
    }

    /** MC {@code shiftedNoise2d(shiftX, shiftZ, yScale, noise)} —
     *  shiftY pinned to zero. */
    public static DensityFunction shiftedNoise2d(DensityFunction shiftX, DensityFunction shiftZ, double yScale, NormalNoise.NoiseParameters noise) {
        return new ShiftedNoise(shiftX, zero(), shiftZ, 1.0, yScale, new DensityFunction.NoiseHolder(noise));
    }

    public static DensityFunction noise(NormalNoise.NoiseParameters noise) {
        return noise(noise, 1.0, 1.0);
    }

    public static DensityFunction noise(NormalNoise.NoiseParameters noise, double xzScale) {
        return noise(noise, xzScale, 1.0);
    }

    public static DensityFunction noise(NormalNoise.NoiseParameters noise, double xzScale, double yScale) {
        return new Noise(new DensityFunction.NoiseHolder(noise), xzScale, yScale);
    }

    /* ---------- shifts ---------- */

    public static DensityFunction shiftA(NormalNoise.NoiseParameters noise) {
        return new ShiftA(new DensityFunction.NoiseHolder(noise));
    }

    public static DensityFunction shiftB(NormalNoise.NoiseParameters noise) {
        return new ShiftB(new DensityFunction.NoiseHolder(noise));
    }

    public static DensityFunction shift(NormalNoise.NoiseParameters noise) {
        return new Shift(new DensityFunction.NoiseHolder(noise));
    }

    /* ---------- blends ---------- */

    public static DensityFunction blendDensity(DensityFunction input) {
        return new BlendDensity(input);
    }

    public static DensityFunction blendAlpha() {
        return BlendAlpha.INSTANCE;
    }

    public static DensityFunction blendOffset() {
        return BlendOffset.INSTANCE;
    }

    /* ---------- selectors / gradients ---------- */

    public static DensityFunction rangeChoice(DensityFunction input, double minInclusive, double maxExclusive,
                                              DensityFunction whenInRange, DensityFunction whenOutOfRange) {
        return new RangeChoice(input, minInclusive, maxExclusive, whenInRange, whenOutOfRange);
    }

    public static DensityFunction endIslands(long seed) {
        return new EndIslandDensityFunction(seed);
    }

    public static DensityFunction weirdScaledSampler(DensityFunction input, NormalNoise.NoiseParameters noise,
                                                     WeirdScaledSampler.RarityValueMapper rarityValueMapper) {
        return new WeirdScaledSampler(input, new DensityFunction.NoiseHolder(noise), rarityValueMapper);
    }

    public static DensityFunction yClampedGradient(int fromY, int toY, double fromValue, double toValue) {
        return new YClampedGradient(fromY, toY, fromValue, toValue);
    }

    /** MC {@code spline(CubicSpline<Point, Coordinate>)}. */
    public static DensityFunction spline(CubicSpline<Spline.Point, Spline.Coordinate> spline) {
        return new Spline(spline);
    }

    /* ---------- arithmetic ---------- */

    public static DensityFunction add(DensityFunction a, DensityFunction b) {
        return TwoArgumentSimpleFunction.create(TwoArgumentSimpleFunction.Type.ADD, a, b);
    }

    public static DensityFunction mul(DensityFunction a, DensityFunction b) {
        return TwoArgumentSimpleFunction.create(TwoArgumentSimpleFunction.Type.MUL, a, b);
    }

    public static DensityFunction min(DensityFunction a, DensityFunction b) {
        return TwoArgumentSimpleFunction.create(TwoArgumentSimpleFunction.Type.MIN, a, b);
    }

    public static DensityFunction max(DensityFunction a, DensityFunction b) {
        return TwoArgumentSimpleFunction.create(TwoArgumentSimpleFunction.Type.MAX, a, b);
    }

    public static DensityFunction constant(double value) {
        return value == 0.0 ? Constant.ZERO : new Constant(value);
    }

    public static DensityFunction zero() {
        return Constant.ZERO;
    }

    public static DensityFunction clamp(DensityFunction input, double min, double max) {
        return new Clamp(input, min, max);
    }

    public static DensityFunction map(DensityFunction input, Mapped.Type type) {
        return Mapped.create(type, input);
    }

    /** MC {@code lerp(first, second, third)} — with the Constant fast path. */
    public static DensityFunction lerp(DensityFunction first, DensityFunction second, DensityFunction third) {
        if (second instanceof Constant c) {
            return lerp(first, c.value(), third);
        }
        DensityFunction cachedFirst = cacheOnce(first);
        DensityFunction oneMinusFirst = add(mul(cachedFirst, constant(-1.0)), constant(1.0));
        return add(mul(second, oneMinusFirst), mul(third, cachedFirst));
    }

    /** MC {@code lerp(first, delta, third)} = {@code first * (third - delta) + delta}. */
    public static DensityFunction lerp(DensityFunction first, double delta, DensityFunction third) {
        return add(mul(first, add(third, constant(-delta))), constant(delta));
    }

    /** MC {@code mapFromUnitTo(df, min, max)} = {@code mid + half*df}. */
    private static DensityFunction mapFromUnitTo(DensityFunction df, double min, double max) {
        double mid = (min + max) * 0.5;
        double half = (max - min) * 0.5;
        return add(constant(mid), mul(constant(half), df));
    }

    /**
     * MC {@code DensityFunctions.BeardifierMarker} (1.21.1) - the marker that
     * {@link NoiseChunk} replaces with the real beardifier. Its own value is
     * always 0.0 (a chunk without structures contributes nothing).
     */
    public enum BeardifierMarker implements BeardifierOrMarker {
        INSTANCE;

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            return 0.0;
        }

        @Override
        public void fillArray(double[] array, DensityFunction.ContextProvider provider) {
            java.util.Arrays.fill(array, 0.0);
        }

        @Override
        public double minValue() {
            return 0.0;
        }

        @Override
        public double maxValue() {
            return 0.0;
        }
    }

    /** MC {@code DensityFunctions.BeardifierOrMarker} - the chunk's beardifier
     *  or the {@link BeardifierMarker} placeholder. */
    public interface BeardifierOrMarker extends DensityFunction.SimpleFunction {
    }
}
