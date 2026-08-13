package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.PureTransformer} (1.21.1) — a
 * transformer that maps each input value with {@link #transform(double)}.
 * Verified against bytecode 2026-08-12: compute = transform(input.compute);
 * fillArray transforms each element.
 */
// [DELTA] — F8.1: PureTransformer del AST de DFs.
public interface PureTransformer extends DensityFunction {

    DensityFunction input();

    @Override
    default double compute(FunctionContext context) {
        return transform(input().compute(context));
    }

    @Override
    default void fillArray(double[] array, ContextProvider provider) {
        input().fillArray(array, provider);
        for (int i = 0; i < array.length; i++) {
            array[i] = transform(array[i]);
        }
    }

    double transform(double value);
}
