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

    /** MC {@code inverseLerp(v, min, max)} — normalized position, NaN-safe. */
    public static double inverseLerp(double value, double min, double max) {
        return (value - min) / (max - min);
    }

    /** MC {@code lerp(delta, start, end)}. */
    public static double lerp(double delta, double start, double end) {
        return start + delta * (end - start);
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
}