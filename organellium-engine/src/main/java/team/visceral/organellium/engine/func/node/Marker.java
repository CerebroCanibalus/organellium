package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.Marker} (1.21.1) — the cache/interp
 * markers. The actual caching is done by the NoiseChunk evaluator (8.1
 * noise layer); here compute/fillArray simply delegate to the wrapped DF and
 * bounds are the wrapped bounds. Verified against bytecode 2026-08-12.
 */
// [DELTA] — F8.1: Marker del AST de DFs.
public final class Marker implements MarkerOrMarked {

    public enum Type {
        Interpolated("interpolated"),
        FlatCache("flat_cache"),
        Cache2D("cache_2d"),
        CacheOnce("cache_once"),
        CacheAllInCell("cache_all_in_cell");

        private final String name;

        Type(String name) {
            this.name = name;
        }

        public String getSerializedName() {
            return name;
        }
    }

    private final Type type;
    private final DensityFunction wrapped;

    public Marker(Type type, DensityFunction wrapped) {
        this.type = type;
        this.wrapped = wrapped;
    }

    @Override
    public double compute(FunctionContext context) {
        return wrapped.compute(context);
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        wrapped.fillArray(array, provider);
    }

    @Override
    public double minValue() {
        return wrapped.minValue();
    }

    @Override
    public double maxValue() {
        return wrapped.maxValue();
    }

    @Override
    public Type type() {
        return type;
    }

    @Override
    public DensityFunction wrapped() {
        return wrapped;
    }
}
