package team.visceral.cytoplasm.vector;

/**
 * Branchless math primitives written for JIT auto-vectorization (F8.1).
 *
 * <p>Loops that only use these ops (no branches, no allocations) over
 * {@code double[]} are auto-vectorized by HotSpot C2 (Superword) into
 * AVX2/AVX-512 — no Vector API required. FastNoiseSIMD shows the ceiling:
 * +700% on simplex noise in C++ with the same shape.</p>
 *
 * <p>Deterministic: every op is bit-exact with its scalar counterpart, so a
 * vectorized loop and a scalar loop over the same data produce identical
 * results (the engine requires internal determinism).</p>
 */
// [DELTA] — Cytoplasm: primitivas branchless para auto-vectorización JIT.
public final class VecMath {

    private VecMath() {
    }

    /** Fused multiply-add {@code a*b+c} — {@link Math#fma} is a JIT intrinsic. */
    public static double fma(double a, double b, double c) {
        return Math.fma(a, b, c);
    }

    /** Linear interpolation {@code a + (b-a)*t} — branchless, exact. */
    public static double lerp(double a, double b, double t) {
        return a + (b - a) * t;
    }

    /** Clamp {@code v} into {@code [min,max]} — branchless (Math.min/max are intrinsics). */
    public static double clamp(double v, double min, double max) {
        return Math.min(Math.max(v, min), max);
    }

    /** Bilinear mix of two lerps: {@code lerp(lerp(a,b,t0), lerp(c,d,t0), t1)}. */
    public static double bilerp(double a, double b, double c, double d, double t0, double t1) {
        return lerp(lerp(a, b, t0), lerp(c, d, t0), t1);
    }

    /** Smoothstep (Hermite) in [0,1] — branchless with clamp. */
    public static double smoothstep(double t) {
        double s = clamp(t, 0.0, 1.0);
        return s * s * (3.0 - 2.0 * s);
    }

    /** Absolute value (intrinsic). */
    public static double abs(double v) {
        return Math.abs(v);
    }

    /** Copy the sign of {@code sign} onto {@code magnitude}. */
    public static double copySign(double magnitude, double sign) {
        return Math.copySign(magnitude, sign);
    }
}
