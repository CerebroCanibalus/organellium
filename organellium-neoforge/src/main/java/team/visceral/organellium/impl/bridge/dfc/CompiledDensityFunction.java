package team.visceral.organellium.impl.bridge.dfc;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Interface implemented by DFC-generated classes. Each compiled class
 * holds references to the vanilla cache objects it needs and evaluates
 * the vanilla DF tree as inline bytecode.
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: interface para clases generadas por el DFC.
public interface CompiledDensityFunction extends DensityFunction {

    /** The original vanilla DF tree root (for diagnostics/parity checks). */
    DensityFunction vanillaRoot();

    /** Hash of the compiled tree structure (for cache key + debug logging). */
    long compilationHash();
}
