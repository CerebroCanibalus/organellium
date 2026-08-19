package team.visceral.organellium.impl.bridge.dfc;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.server.bridge.MinecraftDensityFunctionAdapter;

/**
 * Micro-benchmark for the Density Function Compiler (F8.4.1).
 *
 * <p>Compares the DFC-compiled evaluation path against the vanilla polymorphic
 * dispatch path for a single vanilla {@link DensityFunction}. Both paths go
 * through a {@link MinecraftDensityFunctionAdapter} and use the same engine
 * {@code FunctionContext}, so the only difference measured is the evaluation
 * strategy (inlined bytecode vs. virtual dispatch + reflective walker).</p>
 *
 * <p><b>Fairness:</b> two adapters wrap the SAME delegate — one compiled (DFC),
 * one not (vanilla dispatch). Both translate the engine context to a MC
 * {@code SinglePointContext}, so the comparison isolates the DF evaluation
 * cost, not the context-translation overhead.</p>
 */
// [DELTA] — F8.4.1: DFC micro-benchmark helper (pure, no GL).
public final class DfcBenchmark {

    private DfcBenchmark() {
    }

    /**
     * Result of a single-DF benchmark.
     *
     * @param name       label for the DF (e.g. "finalDensity")
     * @param vanillaNs  nanoseconds for {@code samples} vanilla-dispatch evaluations
     * @param dfcNs      nanoseconds for {@code samples} DFC evaluations (0 if not compiled)
     * @param speedup    {@code vanillaNs / dfcNs} (0.0 if not compiled)
     * @param compiled   whether the DFC path was actually compiled
     */
    public record Result(String name, long vanillaNs, long dfcNs, double speedup, boolean compiled) {
        public String format() {
            return String.format("%-34s vanilla=%7.2fms dfc=%7.2fms speedup=%5.2fx compiled=%b",
                    name, vanillaNs / 1e6, (compiled ? dfcNs : 0) / 1e6, speedup, compiled);
        }
    }

    /**
     * Benchmarks one vanilla DF: vanilla-dispatch adapter vs DFC-compiled adapter.
     *
     * @param name           label for logging
     * @param vanillaAdapter an UNCOMPILED adapter over the delegate (vanilla path)
     * @param dfcAdapter     a COMPILED adapter over the same delegate (DFC path)
     * @param samples        evaluations per path (after warmup)
     * @param baseY          base Y for the sampled column range
     */
    public static Result benchmark(String name,
                                   MinecraftDensityFunctionAdapter vanillaAdapter,
                                   MinecraftDensityFunctionAdapter dfcAdapter,
                                   int samples,
                                   int baseY) {
        boolean compiled = dfcAdapter.compiled() != null;

        // Warmup (JIT + cache state) — both paths exercised.
        int warmup = Math.min(5000, Math.max(1000, samples / 10));
        for (int i = 0; i < warmup; i++) {
            int x = i & 15, y = (i * 7) & 255, z = (i * 13) & 15;
            vanillaAdapter.compute(engineCtx(x, baseY + y, z));
            if (compiled) dfcAdapter.compute(engineCtx(x, baseY + y, z));
        }

        // Vanilla dispatch path: adapter.compute() delegates to delegate.compute(SinglePointContext).
        long t0 = System.nanoTime();
        for (int i = 0; i < samples; i++) {
            int x = i & 15, y = (i * 7) & 255, z = (i * 13) & 15;
            vanillaAdapter.compute(engineCtx(x, baseY + y, z));
        }
        long vanillaNs = System.nanoTime() - t0;

        // DFC path: adapter.compute() uses the inlined bytecode.
        long dfcNs = 0;
        if (compiled) {
            long t1 = System.nanoTime();
            for (int i = 0; i < samples; i++) {
                int x = i & 15, y = (i * 7) & 255, z = (i * 13) & 15;
                dfcAdapter.compute(engineCtx(x, baseY + y, z));
            }
            dfcNs = System.nanoTime() - t1;
        }

        double speedup = compiled && dfcNs > 0 ? (double) vanillaNs / dfcNs : 0.0;
        return new Result(name, vanillaNs, dfcNs, speedup, compiled);
    }

    /** Builds an engine FunctionContext for a single point (no GL, pure coords). */
    private static team.visceral.organellium.engine.func.DensityFunction.FunctionContext engineCtx(int x, int y, int z) {
        return new team.visceral.organellium.engine.func.DensityFunction.SinglePointContext(x, y, z);
    }
}
