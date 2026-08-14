package team.visceral.organellium.engine.func.spline;

import team.visceral.organellium.engine.func.Mth;

import java.util.ArrayList;
import java.util.List;

/**
 * Port of MC's {@code CubicSpline} (1.21.1) — cubic Hermite splines with
 * derivatives, over a generic context {@code C} and coordinate function
 * {@code I extends ToFloatFunction<C>}.
 *
 * <p>Verified against bytecode 2026-08-12:</p>
 * <ul>
 *   <li>{@code Multipoint.apply}: {@code findIntervalStart} (binary search),
 *       {@code linearExtend} outside the range, and the Hermite segment
 *       {@code lerp(t,a,b) + t*(1-t)*lerp(t, c, d)} with
 *       {@code c = d0*(loc1-loc0) - (b-a)}, {@code d = -d1*(loc1-loc0) + (b-a)}</li>
 *   <li>{@code linearExtend}: {@code d == 0 ? value : value + d*(pos-loc)}</li>
 *   <li>{@code create}: validates sizes; bounds = coordinate range extended by
 *       the end derivatives plus every child's bounds</li>
 * </ul>
 */
// [DELTA] — F8.1: CubicSpline de MC portado (splines del router).
public interface CubicSpline<C, I extends ToFloatFunction<C>> extends ToFloatFunction<C> {

    String parityString();

    CubicSpline<C, I> mapAll(CoordinateVisitor<I> visitor);

    static <C, I extends ToFloatFunction<C>> CubicSpline<C, I> constant(float value) {
        return new Constant<>(value);
    }

    static <C, I extends ToFloatFunction<C>> Builder<C, I> builder(I coordinate) {
        return new Builder<>(coordinate);
    }

    /** MC {@code CoordinateVisitor} — transforms the coordinate functions. */
    interface CoordinateVisitor<I> {
        I visit(I coordinate);
    }

    /** MC {@code CubicSpline$Constant} — a constant value. */
    final class Constant<C, I extends ToFloatFunction<C>> implements CubicSpline<C, I> {

        private final float value;

        public Constant(float value) {
            this.value = value;
        }

        @Override
        public float apply(C context) {
            return value;
        }

        @Override
        public String parityString() {
            return "constant(" + value + ")";
        }

        @Override
        public float minValue() {
            return value;
        }

        @Override
        public float maxValue() {
            return value;
        }

        @Override
        public CubicSpline<C, I> mapAll(CoordinateVisitor<I> visitor) {
            return this;
        }

        public float value() {
            return value;
        }
    }

    /** MC {@code CubicSpline$Multipoint} — the piecewise cubic spline. */
    final class Multipoint<C, I extends ToFloatFunction<C>> implements CubicSpline<C, I> {

        private final I coordinate;
        private final float[] locations;
        private final List<CubicSpline<C, I>> values;
        private final float[] derivatives;
        private final float minValue;
        private final float maxValue;

        public Multipoint(I coordinate, float[] locations, List<CubicSpline<C, I>> values,
                          float[] derivatives, float minValue, float maxValue) {
            this.coordinate = coordinate;
            this.locations = locations;
            this.values = values;
            this.derivatives = derivatives;
            this.minValue = minValue;
            this.maxValue = maxValue;
        }

        static <C, I extends ToFloatFunction<C>> Multipoint<C, I> create(
                I coordinate, float[] locations, List<CubicSpline<C, I>> values, float[] derivatives) {
            validateSizes(locations, values, derivatives);
            int last = locations.length - 1;
            float min = Float.POSITIVE_INFINITY;
            float max = Float.NEGATIVE_INFINITY;
            float cMin = coordinate.minValue();
            float cMax = coordinate.maxValue();
            if (cMin < locations[0]) {
                float v = linearExtend(cMin, locations, values.get(0).minValue(), derivatives, 0);
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
            if (cMax > locations[last]) {
                float v = linearExtend(cMax, locations, values.get(last).maxValue(), derivatives, last);
                min = Math.min(min, v);
                max = Math.max(max, v);
            }
            for (CubicSpline<C, I> value : values) {
                min = Math.min(min, value.minValue());
                max = Math.max(max, value.maxValue());
            }
            return new Multipoint<>(coordinate, locations, values, derivatives, min, max);
        }

        private static void validateSizes(float[] locations, List<?> values, float[] derivatives) {
            if (locations.length != values.size() || locations.length != derivatives.length) {
                throw new IllegalArgumentException(
                        "All three arrays must have the same length (" + locations.length + ", "
                                + values.size() + ", " + derivatives.length + ")");
            }
        }

        @Override
        public float apply(C context) {
            float position = coordinate.apply(context);
            int interval = findIntervalStart(locations, position);
            int last = locations.length - 1;
            if (interval < 0) {
                return linearExtend(position, locations, values.get(0).apply(context), derivatives, 0);
            }
            if (interval == last) {
                return linearExtend(position, locations, values.get(last).apply(context), derivatives, last);
            }
            float loc0 = locations[interval];
            float loc1 = locations[interval + 1];
            float t = (position - loc0) / (loc1 - loc0);
            float a = values.get(interval).apply(context);
            float b = values.get(interval + 1).apply(context);
            float d0 = derivatives[interval];
            float d1 = derivatives[interval + 1];
            float c = d0 * (loc1 - loc0) - (b - a);
            float d = -d1 * (loc1 - loc0) + (b - a);
            return Mth.lerp(t, a, b) + t * (1.0F - t) * Mth.lerp(t, c, d);
        }

        private static float linearExtend(float position, float[] locations, float value,
                                          float[] derivatives, int index) {
            float d = derivatives[index];
            if (d == 0.0F) {
                return value;
            }
            return value + d * (position - locations[index]);
        }

        /** MC {@code findIntervalStart} — last index with {@code locations[i] <= position}
         *  (or -1 when before the first point; {@code last} when after). */
        private static int findIntervalStart(float[] locations, float position) {
            return Mth.binarySearch(0, locations.length, i -> position < locations[i]) - 1;
        }

        @Override
        public String parityString() {
            StringBuilder sb = new StringBuilder("multipoint(");
            for (int i = 0; i < locations.length; i++) {
                if (i > 0) {
                    sb.append(",");
                }
                sb.append(locations[i]).append(":").append(values.get(i).parityString())
                        .append(":").append(derivatives[i]);
            }
            return sb.append(")").toString();
        }

        @Override
        public CubicSpline<C, I> mapAll(CoordinateVisitor<I> visitor) {
            List<CubicSpline<C, I>> mapped = new ArrayList<>(values.size());
            for (CubicSpline<C, I> value : values) {
                mapped.add(value.mapAll(visitor));
            }
            return new Multipoint<>(visitor.visit(coordinate), locations, mapped, derivatives, minValue, maxValue);
        }

        @Override
        public float minValue() {
            return minValue;
        }

        @Override
        public float maxValue() {
            return maxValue;
        }

        public I coordinate() {
            return coordinate;
        }

        public float[] locations() {
            return locations;
        }

        public List<CubicSpline<C, I>> values() {
            return values;
        }

        public float[] derivatives() {
            return derivatives;
        }
    }

    /** MC {@code CubicSpline$Builder} — builds a multipoint spline. */
    final class Builder<C, I extends ToFloatFunction<C>> {

        private final I coordinate;
        private final List<Float> locations = new ArrayList<>();
        private final List<CubicSpline<C, I>> values = new ArrayList<>();
        private final List<Float> derivatives = new ArrayList<>();

        public Builder(I coordinate) {
            this.coordinate = coordinate;
        }

        public Builder<C, I> addPoint(float location, float value) {
            return addPoint(location, value, 0.0F);
        }

        public Builder<C, I> addPoint(float location, float value, float derivative) {
            return addPoint(location, new Constant<>(value), derivative);
        }

        public Builder<C, I> addPoint(float location, CubicSpline<C, I> value) {
            return addPoint(location, value, 0.0F);
        }

        private Builder<C, I> addPoint(float location, CubicSpline<C, I> value, float derivative) {
            locations.add(location);
            values.add(value);
            derivatives.add(derivative);
            return this;
        }

        public CubicSpline<C, I> build() {
            if (locations.isEmpty()) {
                throw new IllegalStateException("No points added");
            }
            float[] locs = new float[locations.size()];
            for (int i = 0; i < locs.length; i++) {
                locs[i] = locations.get(i);
            }
            float[] der = new float[derivatives.size()];
            for (int i = 0; i < der.length; i++) {
                der[i] = derivatives.get(i);
            }
            return Multipoint.create(coordinate, locs, values, der);
        }
    }
}
