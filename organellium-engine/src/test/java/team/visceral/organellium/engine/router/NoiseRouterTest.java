package team.visceral.organellium.engine.router;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * NoiseRouter tests — the record is a pure container of 15 density functions;
 * {@code mapAll} must rebuild every field through the visitor.
 */
class NoiseRouterTest {

    private static DensityFunction const1() {
        return DensityFunctions.constant(1.0);
    }

    private static DensityFunction const2() {
        return DensityFunctions.constant(2.0);
    }

    private static NoiseRouter router() {
        return new NoiseRouter(
            const1(), const1(), const1(), const1(),
            const1(), const1(), const1(), const1(),
            const1(), const1(), const1(), const1(),
            const1(), const1(), const1()
        );
    }

    @Test
    void mapAllPreservesAllFields() {
        NoiseRouter r = router();
        // Identity visitor: each DF maps to itself.
        DensityFunction.Visitor identity = new DensityFunction.Visitor() {
            @Override
            public DensityFunction apply(DensityFunction df) {
                return df;
            }
        };
        NoiseRouter mapped = r.mapAll(identity);
        assertSame(r.barrierNoise(), mapped.barrierNoise());
        assertSame(r.finalDensity(), mapped.finalDensity());
        assertSame(r.erosion(), mapped.erosion());
        assertSame(r.depth(), mapped.depth());
        assertSame(r.initialDensityWithoutJaggedness(), mapped.initialDensityWithoutJaggedness());
        assertSame(r.veinGap(), mapped.veinGap());
    }

    @Test
    void mapAllCreatesNewRecord() {
        NoiseRouter r = router();
        NoiseRouter mapped = r.mapAll(new DensityFunction.Visitor() {
            @Override
            public DensityFunction apply(DensityFunction df) {
                return df;
            }
        });
        assertNotSame(r, mapped);
    }

    @Test
    void mapAllAppliesVisitorPerField() {
        NoiseRouter r = router();
        DensityFunction.Visitor plusOne = new DensityFunction.Visitor() {
            @Override
            public DensityFunction apply(DensityFunction df) {
                return DensityFunctions.add(df, DensityFunctions.constant(1.0));
            }
        };
        NoiseRouter mapped = r.mapAll(plusOne);
        // constant(1) + constant(1) = constant(2): check one field via minValue
        assertEquals(2.0, mapped.barrierNoise().minValue(), 1e-9);
        assertEquals(2.0, mapped.finalDensity().minValue(), 1e-9);
        assertEquals(2.0, mapped.lavaNoise().minValue(), 1e-9);
    }
}
