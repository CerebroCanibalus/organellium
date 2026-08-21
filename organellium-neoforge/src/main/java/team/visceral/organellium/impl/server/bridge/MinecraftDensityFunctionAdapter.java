package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.bridge.dfc.CompiledDensityFunction;
import team.visceral.organellium.impl.bridge.dfc.DfProfiler;
import team.visceral.organellium.impl.bridge.dfc.TimelineLogger;
import team.visceral.organellium.impl.bridge.dfc.VanillaTreeCompiler;

/**
 * Wraps a real vanilla {@link DensityFunction} (from {@code RandomState.router()})
 * into the engine's {@link team.visceral.organellium.engine.func.DensityFunction}
 * (F8.3a puente de paridad).
 *
 * <p><b>F8.4.1 DFC integration</b>: when compilation succeeds, {@code compute()}
 * delegates to the compiled function (inlined bytecode with cache calls)
 * instead of the adapter dispatch.</p>
 *
 * <p><b>F8.4.D.1 profiling</b>: when {@code -Dorganellium.dfc.profile=true},
 * every {@code compute()} and {@code fillArray()} records its wall time
 * under the DF's simple class name into {@link DfProfiler}.</p>
 */
// [DELTA] — F8.3a: adaptador DF de MC → DF del engine. F8.4.1: DFC integration. F8.4.A: perf fixes. F8.4.D.1: legible profiling.
public final class MinecraftDensityFunctionAdapter implements team.visceral.organellium.engine.func.DensityFunction {

    private final DensityFunction delegate;
    /** The compiled function (null if compilation failed or not attempted). */
    private CompiledDensityFunction compiled;
    /** Counts total compute() calls — only incremented when logging is enabled. */
    public static long computeCount;

    public MinecraftDensityFunctionAdapter(DensityFunction delegate) {
        this.delegate = delegate;
    }

    @Override
    public double compute(team.visceral.organellium.engine.func.DensityFunction.FunctionContext context) {
        // F8.4.D.1 DIAG: one-shot diagnostic for the first call to confirm flag wiring.
        if (!diagPrinted) {
            diagPrinted = true;
            System.out.println("[MDFA.diag] isEnabled()=" + DfProfiler.isEnabled()
                + " property=" + System.getProperty("organellium.dfc.profile")
                + " compiled=" + (compiled != null)
                + " delegate=" + delegate.getClass().getSimpleName());
        }
        if (!DfProfiler.isEnabled()) {
            if (compiled != null) return compiled.compute(context);
            return delegate.compute(new DensityFunction.SinglePointContext(
                context.blockX(), context.blockY(), context.blockZ()));
        }
        String name = dfName();
        long t0 = System.nanoTime();
        try {
            if (compiled != null) return compiled.compute(context);
            return delegate.compute(new DensityFunction.SinglePointContext(
                context.blockX(), context.blockY(), context.blockZ()));
        } finally {
            long elapsed = System.nanoTime() - t0;
            DfProfiler.record(name, elapsed);
            // F8.4.D.6: any single call > 2ms is an outlier worth recording in
            // the timeline so we can see WHEN it happened (JIT warmup? GC?).
            TimelineLogger.recordOutlier(name, elapsed, 2_000_000L);
        }
    }

    private static boolean diagPrinted = false;

    @Override
    public void fillArray(double[] array, team.visceral.organellium.engine.func.DensityFunction.ContextProvider provider) {
        if (!DfProfiler.isEnabled()) {
            if (compiled != null) {
                compiled.fillArray(array, provider);
                return;
            }
            for (int i = 0; i < array.length; i++) {
                array[i] = compute(provider.forIndex(i));
            }
            return;
        }
        String name = dfName() + ".fillArray";
        long t0 = System.nanoTime();
        try {
            if (compiled != null) { compiled.fillArray(array, provider); return; }
            for (int i = 0; i < array.length; i++) {
                array[i] = compute(provider.forIndex(i));
            }
        } finally {
            long elapsed = System.nanoTime() - t0;
            DfProfiler.record(name, elapsed);
            TimelineLogger.recordOutlier(name, elapsed, 2_000_000L);
        }
    }

    @Override
    public team.visceral.organellium.engine.func.DensityFunction mapAll(
            team.visceral.organellium.engine.func.DensityFunction.Visitor visitor) {
        return visitor.apply(this);
    }

    @Override
    public double minValue() {
        return delegate.minValue();
    }

    @Override
    public double maxValue() {
        return delegate.maxValue();
    }

    /** The wrapped vanilla function. */
    public DensityFunction delegate() {
        return delegate;
    }

    /** The compiled function (null if not compiled). */
    public CompiledDensityFunction compiled() {
        return compiled;
    }

    /**
     * Attempt to compile the vanilla DF tree into optimized bytecode.
     * If compilation succeeds, {@code compute()} will use the compiled function.
     */
    public boolean tryCompile(VanillaTreeCompiler compiler) {
        if (compiled != null) return true;
        compiled = compiler.compile(delegate);
        return compiled != null;
    }

    /** Short human-readable label for this DF, used in the profiler summary. */
    private String dfName() {
        if (compiled != null) {
            String cn = compiled.getClass().getSimpleName();
            // Strip "CompiledDF_" prefix for readability.
            int u = cn.indexOf('_');
            return u >= 0 ? cn.substring(u + 1) : cn;
        }
        String cn = delegate.getClass().getName();
        int dot = cn.lastIndexOf('.');
        int dollar = cn.lastIndexOf('$');
        int cut = Math.max(dot, dollar);
        return cut >= 0 ? cn.substring(cut + 1) : cn;
    }
}
