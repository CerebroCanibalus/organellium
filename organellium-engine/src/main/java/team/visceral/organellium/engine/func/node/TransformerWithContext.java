package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.TransformerWithContext} (1.21.1) — a
 * transformer that also sees the context (blender). Verified against bytecode
 * 2026-08-12: compute = transform(context, input.compute(context)).
 */
// [DELTA] — F8.1: TransformerWithContext del AST de DFs.
public interface TransformerWithContext extends DensityFunction {

    DensityFunction input();

    @Override
    default double compute(FunctionContext context) {
        return transform(context, input().compute(context));
    }

    @Override
    default void fillArray(double[] array, ContextProvider provider) {
        input().fillArray(array, provider);
        for (int i = 0; i < array.length; i++) {
            FunctionContext context = provider.forIndex(i);
            array[i] = transform(context, array[i]);
        }
    }

    double transform(FunctionContext context, double value);
}
