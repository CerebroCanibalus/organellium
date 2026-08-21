package team.visceral.organellium.impl.bridge.dfc;

import net.minecraft.world.level.levelgen.DensityFunction;

import java.lang.reflect.Method;

/**
 * Unwraps MC 1.21.1's HolderHolder wrapper from a {@link DensityFunction}.
 *
 * <p>HolderHolder is the trivial wrapper Mojang puts around each {@code Holder<DensityFunction>}
 * at the root of the {@code NoiseRouter} fields (e.g. {@code finalDensity}, {@code barrierNoise}).
 * It is package-private ({@code DensityFunctions$HolderHolder}) so we use reflection.</p>
 *
 * <p>The walker already unwraps HolderHolder during AST construction — but the {@code vanillaRoot}
 * passed to the bytecode generator is stored as {@code ref_0} and used by {@code OpaqueNode}
 * fallbacks. Without unwrapping, every fallback call goes through the holder delegation
 * path (4.6µs each × 825k calls = 3.82s on seed 1024 overworld fill).</p>
 *
 * <p><b>F8.4.D.7</b>: this unwrap eliminates that overhead. The compiled bytecode's
 * OpaqueNode fallbacks now point at the inner DF directly, not the wrapper.</p>
 */
// [DELTA] — F8.4.D.7: HolderHolder unwrap for DFC ref_0.
public final class HolderHolderUnwrap {

    private static final String HOLDER_HOLDER_NAME = "HolderHolder";

    private HolderHolderUnwrap() {}

    /**
     * If the given DF is a HolderHolder wrapper, return the inner DF it wraps.
     * Otherwise, return the DF unchanged. Handles nested wrappers (rare but possible).
     */
    public static DensityFunction unwrap(DensityFunction df) {
        if (df == null) return null;
        // Check class name (avoid hard-coding package-private class reference).
        if (!df.getClass().getSimpleName().equals(HOLDER_HOLDER_NAME)) {
            return df;
        }
        try {
            // DensityFunctions$HolderHolder has a public method function() returning Holder<DensityFunction>.
            Method functionMethod = df.getClass().getMethod("function");
            Object holder = functionMethod.invoke(df);
            if (holder == null) return df;
            // Holder.value() returns the inner DensityFunction (MC's Holder is a sealed API).
            Method valueMethod = holder.getClass().getMethod("value");
            Object inner = valueMethod.invoke(holder);
            if (inner instanceof DensityFunction innerDf) {
                // Recurse in case of nested wrappers (defensive).
                return unwrap(innerDf);
            }
            return df;
        } catch (Exception e) {
            // Reflection failure: safe to leave the wrapper — the DFC will still work,
            // just with the original overhead.
            return df;
        }
    }
}