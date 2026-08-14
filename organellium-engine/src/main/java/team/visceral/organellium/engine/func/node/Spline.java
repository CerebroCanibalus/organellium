package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.spline.CubicSpline;
import team.visceral.organellium.engine.func.spline.ToFloatFunction;

/**
 * Port of MC's {@code DensityFunctions.Spline} (1.21.1) — a {@link CubicSpline}
 * over density functions (the continentalness/erosion/weirdness splines of the
 * overworld router).
 *
 * <p>Verified against bytecode 2026-08-12: compute = spline.apply(new Point(ctx));
 * min/max = spline bounds as double; fillArray = fillAllDirectly; mapAll maps
 * every coordinate function.</p>
 */
// [DELTA] — F8.1: Spline del AST de DFs (cierra el AST).
public final class Spline implements DensityFunction {

    /** MC {@code Spline.Point} — wraps the context as the spline input. */
    public record Point(FunctionContext context) {
    }

    /** MC {@code Spline.Coordinate} — a density function as a float function
     *  of the point (the spline's coordinate/axis). */
    public record Coordinate(DensityFunction value) implements ToFloatFunction<Point> {

        @Override
        public float apply(Point point) {
            return (float) value.compute(point.context());
        }

        @Override
        public float minValue() {
            return (float) value.minValue();
        }

        @Override
        public float maxValue() {
            return (float) value.maxValue();
        }

        public Coordinate mapAll(Visitor visitor) {
            return new Coordinate(value.mapAll(visitor));
        }
    }

    private final CubicSpline<Point, Coordinate> spline;

    public Spline(CubicSpline<Point, Coordinate> spline) {
        this.spline = spline;
    }

    @Override
    public double compute(FunctionContext context) {
        return (double) spline.apply(new Point(context));
    }

    @Override
    public void fillArray(double[] array, ContextProvider provider) {
        provider.fillAllDirectly(array, this);
    }

    @Override
    public DensityFunction mapAll(Visitor visitor) {
        return visitor.apply(new Spline(spline.mapAll(coordinate -> coordinate.mapAll(visitor))));
    }

    @Override
    public double minValue() {
        return (double) spline.minValue();
    }

    @Override
    public double maxValue() {
        return (double) spline.maxValue();
    }

    public CubicSpline<Point, Coordinate> spline() {
        return spline;
    }
}
