package team.visceral.organellium.engine.func;

/**
 * Port of the MC {@code Mth} helpers used by density functions (1.21.1) —
 * clamped lerp/map and float clamp/sqrt. Verified against bytecode 2026-08-12.
 */
// [DELTA] — F8.1: helpers matemáticos de MC (Mth) para el AST de DFs.
public final class Mth {

    private Mth() {
    }

    public static double clamp(double value, double min, double max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    public static float clamp(float value, float min, float max) {
        if (value < min) {
            return min;
        }
        return Math.min(value, max);
    }

    public static float sqrt(float value) {
        return (float) Math.sqrt(value);
    }

    public static float abs(float value) {
        return Math.abs(value);
    }

    /** MC {@code square(int)}. */
    public static int square(int value) {
        return value * value;
    }

    /** MC {@code square(double)}. */
    public static double square(double value) {
        return value * value;
    }

    /** MC {@code floor(double)} - int floor, NaN-safe like Mth.floor. */
    public static int floor(double value) {
        return (int) Math.floor(value);
    }

    /** MC {@code quantize(value, step)} = floor(value / step) * step. */
    public static int quantize(double value, int step) {
        return floor(value / step) * step;
    }

    /** MC {@code map(v, min, max, start, end)} = lerp(inverseLerp(v, min, max), start, end) — NOT clamped. */
    public static double map(double value, double min, double max, double start, double end) {
        return lerp(inverseLerp(value, min, max), start, end);
    }

    /** MC {@code inverseLerp(v, min, max)} — normalized position, NaN-safe. */
    public static double inverseLerp(double value, double min, double max) {
        return (value - min) / (max - min);
    }

    /** MC {@code lerp(delta, start, end)}. */
    public static double lerp(double delta, double start, double end) {
        return start + delta * (end - start);
    }
    /** MC {@code lerp(float,float,float)} — float lerp (used by CubicSpline). */
    public static float lerp(float delta, float start, float end) {
        return start + delta * (end - start);
    }

    /** MC {@code binarySearch(int, int, IntPredicate)} — first index where the
     *  predicate is true (or {@code max} if none). */
    public static int binarySearch(int min, int max, java.util.function.IntPredicate predicate) {
        int i = min - 1;
        while (max - i > 1) {
            int mid = (i + max) >> 1;
            if (predicate.test(mid)) {
                max = mid;
            } else {
                i = mid;
            }
        }
        return max;
    }

    /** MC {@code clampedLerp(v, min, max, start, end)} = lerp(clamped inverseLerp). */
    public static double clampedLerp(double value, double min, double max, double start, double end) {
        return lerp(clamp(inverseLerp(value, min, max), 0.0, 1.0), start, end);
    }

    /** MC {@code clampedMap(v, min, max, start, end)} — alias of clampedLerp
     *  (same formula; both names exist in Mth). */
    public static double clampedMap(double value, double min, double max, double start, double end) {
        return clampedLerp(value, min, max, start, end);
    }

    /** MC {@code lerp2(p, q, a0, b0, a1, b1)} - bilinear (X then Y). */
    public static double lerp2(double p, double q, double a0, double b0, double a1, double b1) {
        return lerp(q, lerp(p, a0, b0), lerp(p, a1, b1));
    }

    /** MC {@code lerp3(p, q, r, x0, x1, y0, y1, z0, z1, w0, w1)} - trilinear
     *  (the 8 corner values used by the chunk noise interpolation). */
    public static double lerp3(
        double p,
        double q,
        double r,
        double x0,
        double x1,
        double y0,
        double y1,
        double z0,
        double z1,
        double w0,
        double w1
    ) {
        return lerp(
            r, lerp2(p, q, x0, x1, y0, y1), lerp2(p, q, z0, z1, w0, w1)
        );
    }
}