package team.visceral.organellium.engine.func.spline;

/**
 * Port of MC's {@code ToFloatFunction} (1.21.1) — the float-returning
 * function used by {@link CubicSpline}.
 */
// [DELTA] — F8.1: ToFloatFunction de MC portada.
public interface ToFloatFunction<C> {

    ToFloatFunction<Float> IDENTITY = new ToFloatFunction<>() {
        @Override
        public float apply(Float value) {
            return value;
        }

        @Override
        public float minValue() {
            return Float.NEGATIVE_INFINITY;
        }

        @Override
        public float maxValue() {
            return Float.POSITIVE_INFINITY;
        }
    };

    float apply(C value);

    float minValue();

    float maxValue();

    static ToFloatFunction<Float> createUnlimited(java.util.function.DoubleUnaryOperator function) {
        return new ToFloatFunction<>() {
            @Override
            public float apply(Float value) {
                return (float) function.applyAsDouble(value);
            }

            @Override
            public float minValue() {
                return Float.NEGATIVE_INFINITY;
            }

            @Override
            public float maxValue() {
                return Float.POSITIVE_INFINITY;
            }
        };
    }
}
