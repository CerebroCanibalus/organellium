package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.bridge.dfc.CompiledDensityFunction;
import team.visceral.organellium.impl.bridge.dfc.VanillaTreeCompiler;

/**
 * Wraps a real vanilla {@link DensityFunction} (from {@code RandomState.router()})
 * into the engine's {@link team.visceral.organellium.engine.func.DensityFunction}
 * (F8.3a puente de paridad).
 *
 * <p>INNOVACIÓN: cero traducción de árboles de DFs — el puente NO porta
 * {@code NoiseRouterData}; envuelve las 15 DFs reales de MC y deja que el
 * engine consuma el router de vanilla tal cual. Cada {@code compute(ctx)}
 * traduce el contexto del engine a un {@code SinglePointContext} de MC.</p>
 *
 * <p><b>F8.4.1 DFC integration</b>: when compilation succeeds, {@code compute()}
 * delegates to the compiled function (inlined bytecode with cache calls)
 * instead of the adapter dispatch.</p>
 */
// [DELTA] — F8.3a: adaptador DF de MC → DF del engine. F8.4.1: DFC integration.
public final class MinecraftDensityFunctionAdapter implements team.visceral.organellium.engine.func.DensityFunction {

    private final DensityFunction delegate;
    /** The compiled function (null if compilation failed or not attempted). */
    private CompiledDensityFunction compiled;
    /** Counts total compute() calls across all adapters — to verify caching. */
    public static long computeCount;

    public MinecraftDensityFunctionAdapter(DensityFunction delegate) {
        this.delegate = delegate;
    }

    @Override
    public double compute(team.visceral.organellium.engine.func.DensityFunction.FunctionContext context) {
        computeCount++;
        if (compiled != null) {
            return compiled.compute(context);
        }
        return delegate.compute(new DensityFunction.SinglePointContext(
            context.blockX(), context.blockY(), context.blockZ()));
    }

    @Override
    public void fillArray(double[] array, team.visceral.organellium.engine.func.DensityFunction.ContextProvider provider) {
        if (compiled != null) {
            compiled.fillArray(array, provider);
            return;
        }
        for (int i = 0; i < array.length; i++) {
            array[i] = compute(provider.forIndex(i));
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
     *
     * @param compiler the DFC compiler
     * @return true if compilation succeeded
     */
    public boolean tryCompile(VanillaTreeCompiler compiler) {
        if (compiled != null) return true;
        compiled = compiler.compile(delegate);
        return compiled != null;
    }
}
