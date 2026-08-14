package team.visceral.organellium.engine.func.spline;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;
import team.visceral.organellium.engine.func.node.Spline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * F8.1 — CubicSpline + el nodo Spline de DFs (fidelidad al bytecode 1.21.1).
 */
class CubicSplineTest {

    private static final DensityFunction.FunctionContext CTX = new DensityFunction.SinglePointContext(1, 2, 3);

    /** A coordinate that reads a constant float from the context (via a DF). */
    private static Spline.Coordinate coord(double value) {
        return new Spline.Coordinate(DensityFunctions.constant(value));
    }

    @Test
    void constantSpline() {
        CubicSpline<Spline.Point, Spline.Coordinate> s = CubicSpline.constant(5.0F);
        assertEquals(5.0F, s.apply(new Spline.Point(CTX)), 0.0F);
        assertEquals(5.0F, s.minValue(), 0.0F);
        assertEquals(5.0F, s.maxValue(), 0.0F);
    }

    @Test
    void linearSplineInterpolates() {
        // Two points (0, 0) and (10, 20): at 5 the value is 10.
        CubicSpline<Spline.Point, Spline.Coordinate> s = CubicSpline.<Spline.Point, Spline.Coordinate>builder(coord(5.0))
                .addPoint(0.0F, 0.0F)
                .addPoint(10.0F, 20.0F)
                .build();
        // apply() uses the coordinate function -> 5.0 -> midpoint.
        assertEquals(10.0F, s.apply(new Spline.Point(CTX)), 1e-4F);
        assertEquals(0.0F, s.minValue(), 1e-4F);
        assertEquals(20.0F, s.maxValue(), 1e-4F);
    }

    @Test
    void linearExtendOutsideRange() {
        // Point before the first: linearExtend uses derivative 0 -> clamped to first value.
        CubicSpline<Spline.Point, Spline.Coordinate> s = CubicSpline.<Spline.Point, Spline.Coordinate>builder(coord(-5.0))
                .addPoint(0.0F, 10.0F)
                .addPoint(10.0F, 20.0F)
                .build();
        assertEquals(10.0F, s.apply(new Spline.Point(CTX)), 1e-4F); // -5 before 0 -> first value
        CubicSpline<Spline.Point, Spline.Coordinate> s2 = CubicSpline.<Spline.Point, Spline.Coordinate>builder(coord(15.0))
                .addPoint(0.0F, 10.0F)
                .addPoint(10.0F, 20.0F)
                .build();
        assertEquals(20.0F, s2.apply(new Spline.Point(CTX)), 1e-4F); // 15 after 10 -> last value
    }

    @Test
    void hermiteMatchesManualFormula() {
        // Points (0, 10, d0=2) and (10, 20, d1=-1): at midpoint t=0.5 the formula is
        // lerp(0.5,10,20) + 0.25 * lerp(0.5, c, d)
        // c = d0*(loc1-loc0) - (b-a) = 2*10 - 10 = 10
        // d = -d1*(loc1-loc0) + (b-a) = -(-1)*10 + 10 = 20
        // = 15 + 0.25 * (0.5*10 + 0.5*20) = 15 + 0.25*15 = 18.75
        CubicSpline<Spline.Point, Spline.Coordinate> s = CubicSpline.<Spline.Point, Spline.Coordinate>builder(coord(5.0))
                .addPoint(0.0F, 10.0F, 2.0F)
                .addPoint(10.0F, 20.0F, -1.0F)
                .build();
        assertEquals(18.75F, s.apply(new Spline.Point(CTX)), 1e-4F);
    }

    @Test
    void splineNodeWrapsAndMaps() {
        CubicSpline<Spline.Point, Spline.Coordinate> inner =
                CubicSpline.<Spline.Point, Spline.Coordinate>builder(coord(5.0))
                        .addPoint(0.0F, 0.0F)
                        .addPoint(10.0F, 20.0F)
                        .build();
        DensityFunction df = DensityFunctions.spline(inner);
        assertEquals(10.0, df.compute(CTX), 1e-4);
        assertEquals(0.0, df.minValue(), 1e-4);
        assertEquals(20.0, df.maxValue(), 1e-4);
        // mapAll with identity visitor keeps the value.
        DensityFunction mapped = df.mapAll(f -> f);
        assertEquals(10.0, mapped.compute(CTX), 1e-4);
    }

    @Test
    void nestedSplinesAreDeterministic() {
        CubicSpline<Spline.Point, Spline.Coordinate> inner =
                CubicSpline.<Spline.Point, Spline.Coordinate>builder(coord(5.0))
                        .addPoint(0.0F, 0.0F)
                        .addPoint(10.0F, 20.0F)
                        .build();
        DensityFunction df = DensityFunctions.spline(inner);
        for (int i = 0; i < 10; i++) {
            DensityFunction.FunctionContext ctx = new DensityFunction.SinglePointContext(i, i, i);
            assertEquals(df.compute(ctx), df.compute(ctx), 0.0);
        }
        assertTrue(Double.isFinite(df.compute(CTX)));
    }
}
