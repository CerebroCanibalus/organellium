package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.bridge.dfc.CompiledDensityFunction;
import team.visceral.organellium.impl.bridge.dfc.DfcConfig;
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
 * <p><b>F8.4.A</b>: computeCount only incremented when logging is enabled (was
 * unconditional thread-safe overhead in hot path).</p>
 */
// [DELTA] — F8.3a: adaptador DF de MC → DF del engine. F8.4.1: DFC integration. F8.4.A: perf fixes.
public final class MinecraftDensityFunctionAdapter implements team.visceral.organellium.engine.func.DensityFunction {

    private final DensityFunction delegate;
    /** The compiled function (null if compilation failed or not attempted). */
    private CompiledDensityFunction compiled;
    /** Counts total compute() calls — only incremented when DfcConfig.logCompilation is true. */
    public static long computeCount;

    public MinecraftDensityFunctionAdapter(DensityFunction delegate) {
        this.delegate = delegate;
    }

    @Override
    public double compute(team.visceral.organellium.engine.func.DensityFunction.FunctionContext context) {
        if (compiled != null) {
            return compiled.compute(context);
        }
        if (DfcConfig.logCompilation) computeCount++;
        return delegate.compute(new DensityFunction.SinglePointContext(
            context.blockX(), context.blockY(), context.blockZ()));
    }

    @Override
    public void fillArray(double[] array, team.visceral.organellium.engine.func.DensityFunction.ContextProvider provider) {
        long t0 = System.nanoTime();
        if (compiled != null) {
            compiled.fillArray(array, provider);
            long t1 = System.nanoTime();
            adapterFillArrayCompiledNs += (t1 - t0);
            adapterFillArrayCompiledCalls++;
            if (adapterFillArrayLogged < 3) {
                System.out.println("[Adapter] fillArray COMPILED: time=" + ((t1 - t0) / 1e6) + "ms len=" + array.length);
                adapterFillArrayLogged++;
            }
            return;
        }
        for (int i = 0; i < array.length; i++) {
            array[i] = compute(provider.forIndex(i));
        }
        long t1 = System.nanoTime();
        adapterFillArrayUncompiledNs += (t1 - t0);
        adapterFillArrayUncompiledCalls++;
        if (adapterFillArrayLogged < 3) {
            System.out.println("[Adapter] fillArray UNCOMPILED: time=" + ((t1 - t0) / 1e6) + "ms len=" + array.length + " df=" + delegate.getClass().getSimpleName());
            adapterFillArrayLogged++;
        }
    }
    
    // F8.4.D.1 DEEP DEBUG
    public static long adapterFillArrayCompiledNs = 0;
    public static long adapterFillArrayCompiledCalls = 0;
    public static long adapterFillArrayUncompiledNs = 0;
    public static long adapterFillArrayUncompiledCalls = 0;
    private static int adapterFillArrayLogged = 0;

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
}
