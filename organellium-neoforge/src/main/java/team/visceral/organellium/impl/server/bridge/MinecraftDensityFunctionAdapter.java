package team.visceral.organellium.impl.server.bridge;

import net.minecraft.world.level.levelgen.DensityFunction;

/**
 * Wraps a real vanilla {@link DensityFunction} (from {@code RandomState.router()})
 * into the engine's {@link team.visceral.organellium.engine.func.DensityFunction}
 * (F8.3a puente de paridad).
 *
 * <p>INNOVACIÓN: cero traducción de árboles de DFs — el puente NO porta
 * {@code NoiseRouterData}; envuelve las 15 DFs reales de MC y deja que el
 * engine consuma el router de vanilla tal cual. Cada {@code compute(ctx)}
 * traduce el contexto del engine a un {@code SinglePointContext} de MC.</p>
 */
// [DELTA] — F8.3a: adaptador DF de MC → DF del engine.
public final class MinecraftDensityFunctionAdapter implements team.visceral.organellium.engine.func.DensityFunction {

    private final DensityFunction delegate;

    public MinecraftDensityFunctionAdapter(DensityFunction delegate) {
        this.delegate = delegate;
    }

    @Override
    public double compute(team.visceral.organellium.engine.func.DensityFunction.FunctionContext context) {
        return delegate.compute(new DensityFunction.SinglePointContext(
            context.blockX(), context.blockY(), context.blockZ()));
    }

    @Override
    public void fillArray(double[] array, team.visceral.organellium.engine.func.DensityFunction.ContextProvider provider) {
        for (int i = 0; i < array.length; i++) {
            array[i] = compute(provider.forIndex(i));
        }
    }

    @Override
    public team.visceral.organellium.engine.func.DensityFunction mapAll(
            team.visceral.organellium.engine.func.DensityFunction.Visitor visitor) {
        // The engine's mapAll transforms the AST; for a delegate we cannot
        // descend into the vanilla tree — identity is the honest answer for
        // parity (the vanilla router is already fully resolved).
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
}
