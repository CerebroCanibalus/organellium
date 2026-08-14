package team.visceral.organellium.engine.biome;

/**
 * Port of MC's {@code Climate.Parameter} (1.21.1) — a quantized [min,max]
 * range. Verified against bytecode 2026-08-12:
 * {@code distance(v) = v > max ? v - max : max(min - v, 0)} (0 inside the range).
 */
// [DELTA] — F8.1: Parameter de Climate portado.
public record Parameter(long min, long max) {

    public static Parameter point(float value) {
        return span(value, value);
    }

    public static Parameter span(float min, float max) {
        return new Parameter(Climate.quantizeCoord(min), Climate.quantizeCoord(max));
    }

    public static Parameter span(Parameter a, Parameter b) {
        return new Parameter(Math.min(a.min, b.min), Math.max(a.max, b.max));
    }

    /** MC {@code distance(long)} — 0 inside, distance to the nearest edge outside. */
    public long distance(long value) {
        long over = value - max;
        long under = min - value;
        if (over > 0) {
            return over;
        }
        return Math.max(under, 0);
    }

    public long distance(Parameter other) {
        long over = other.max - max;
        long under = min - other.min;
        if (over > 0) {
            return over;
        }
        return Math.max(under, 0);
    }

    /** MC {@code span(Parameter)} — the union of this and the other range. */
    public Parameter span(Parameter other) {
        if (other == null) {
            return this;
        }
        return new Parameter(Math.min(min, other.min), Math.max(max, other.max));
    }
}
