package team.visceral.organellium.engine.aquifer;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;
import team.visceral.organellium.engine.func.DimensionConstants;
import team.visceral.organellium.engine.noise.NoiseChunk;
import team.visceral.organellium.engine.noise.NoiseSettings;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.XoroshiroRandomSource;
import team.visceral.organellium.engine.router.NoiseRouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Aquifer tests. The aquifer is the pure 3-center pressure field that fills
 * the terrain with water/lava. Because the vanilla overworld router
 * ({@code NoiseRouterData}) is NOT ported (the NeoForge bridge provides it
 * from {@code RandomState}), these tests use constant/simple DFs to validate:
 * <ul>
 *   <li>determinism: same seed + same DFs → same fluid everywhere</li>
 *   <li>disabled aquifer: density &gt; 0 → solid, else global fluid</li>
 *   <li>global picker: lava below -54, water below sea level, air above</li>
 *   <li>deep dark region detection (1-line helper, bytecode-verified)</li>
 *   <li>dimension constants (WAY_BELOW_MIN_Y etc., bytecode-verified)</li>
 *   <li>fluid only where density ≤ 0</li>
 * </ul>
 */
class AquiferTest {

    private static final NoiseSettings OVERWORLD = NoiseSettings.OVERWORLD_NOISE_SETTINGS;
    private static final int SEA_LEVEL = 63;

    private static DensityFunction c(double v) {
        return DensityFunctions.constant(v);
    }

    private static NoiseRouter allConstantRouter(double v) {
        return new NoiseRouter(
            c(v), c(v), c(v), c(v),
            c(v), c(v), c(v), c(v),
            c(v), c(v), c(v), c(v),
            c(v), c(v), c(v)
        );
    }

    private static FluidPicker vanillaPicker() {
        return FluidPicker.vanilla(SEA_LEVEL, FluidKind.WATER);
    }

    private static PositionalRandomFactory randomFactory(long seed) {
        return new XoroshiroRandomSource(seed).forkPositional();
    }

    private static NoiseChunk overworldChunk() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        chunk.setInitialDensityNoJaggedness(c(0.5));
        return chunk;
    }

    // ---------------------------------------------------------------- disabled

    @Test
    void disabledAquiferReturnsNullAboveDensityZero() {
        Aquifer aquifer = Aquifer.createDisabled(vanillaPicker());
        DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(0, 0, 0);
        assertNull(aquifer.computeSubstance(ctx, 1.0));  // solid
        assertFalse(aquifer.shouldScheduleFluidUpdate());
    }

    @Test
    void disabledAquiferReturnsGlobalFluidBelowDensityZero() {
        Aquifer aquifer = Aquifer.createDisabled(vanillaPicker());
        DensityFunction.SinglePointContext below = new DensityFunction.SinglePointContext(0, 50, 0);
        DensityFunction.SinglePointContext above = new DensityFunction.SinglePointContext(0, 64, 0);
        // density <= 0 → global fluid at that y: 50 < 63 → WATER; 64 >= 63 → AIR
        assertSame(FluidKind.WATER, aquifer.computeSubstance(below, -1.0));
        assertSame(FluidKind.AIR, aquifer.computeSubstance(above, -1.0));
    }

    // ------------------------------------------------------------------ picker

    @Test
    void vanillaPickerLavaBelowMinus54() {
        FluidStatus status = vanillaPicker().computeFluid(0, -60, 0);
        assertSame(FluidKind.LAVA, status.at(-60));
    }

    @Test
    void vanillaPickerWaterBelowSeaLevel() {
        FluidStatus status = vanillaPicker().computeFluid(0, 0, 0);
        assertSame(FluidKind.WATER, status.at(0));
        assertSame(FluidKind.AIR, status.at(SEA_LEVEL));
    }

    @Test
    void vanillaPickerAirAboveSeaLevel() {
        FluidStatus status = vanillaPicker().computeFluid(0, 80, 0);
        assertSame(FluidKind.AIR, status.at(80));
    }

    // ------------------------------------------------------------ dimension ctes

    @Test
    void dimensionConstantsBytecodeVerified() {
        assertEquals(12, DimensionConstants.BITS_FOR_Y);
        assertEquals(4064, DimensionConstants.Y_SIZE);
        assertEquals(2031, DimensionConstants.MAX_Y);
        assertEquals(-2032, DimensionConstants.MIN_Y);
        assertEquals(32496, DimensionConstants.WAY_ABOVE_MAX_Y);
        assertEquals(-32512, DimensionConstants.WAY_BELOW_MIN_Y);
    }

    // ------------------------------------------------------------- deep dark

    @Test
    void deepDarkRegionDetected() {
        DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(0, 0, 0);
        // erosion < -0.225 && depth > 0.9 → deep dark
        assertTrue(Aquifer.isDeepDarkRegion(c(-0.5), c(1.5), ctx));
        // erosion high → not deep dark
        assertFalse(Aquifer.isDeepDarkRegion(c(0.0), c(1.5), ctx));
        // depth low → not deep dark
        assertFalse(Aquifer.isDeepDarkRegion(c(-0.5), c(0.5), ctx));
        // boundary values (bytecode: strict < and >)
        assertFalse(Aquifer.isDeepDarkRegion(c(-0.225), c(1.5), ctx));
        assertFalse(Aquifer.isDeepDarkRegion(c(-0.5), c(0.9), ctx));
    }

    // ------------------------------------------------------------ determinism

    @Test
    void sameSeedProducesSameSubstances() {
        NoiseChunk chunk1 = overworldChunk();
        NoiseChunk chunk2 = overworldChunk();
        Aquifer a1 = Aquifer.create(chunk1, 0, 0, allConstantRouter(0.0), randomFactory(42L), OVERWORLD.minY(), OVERWORLD.height(), vanillaPicker());
        Aquifer a2 = Aquifer.create(chunk2, 0, 0, allConstantRouter(0.0), randomFactory(42L), OVERWORLD.minY(), OVERWORLD.height(), vanillaPicker());

        for (int y = -60; y < 80; y += 4) {
            DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(1, y, 2);
            assertEquals(a1.computeSubstance(ctx, -1.0), a2.computeSubstance(ctx, -1.0),
                "determinism at y=" + y);
        }
    }

    @Test
    void differentSeedsMayDiffer() {
        // Steep position-dependent floodedness: aquifer centers (drawn from the
        // RNG) land in regions with different fluid levels (one above the d0/d1
        // thresholds, one below), so the pressure field differs between seeds.
        DensityFunction flooded = new DensityFunction.SimpleFunction() {
            @Override
            public double compute(DensityFunction.FunctionContext c) {
                return 0.1 * c.blockX();
            }

            @Override
            public double minValue() {
                return Double.NEGATIVE_INFINITY;
            }

            @Override
            public double maxValue() {
                return Double.POSITIVE_INFINITY;
            }
        };
        NoiseRouter router = new NoiseRouter(
            c(0.0), flooded, c(0.0), c(0.0),
            c(0.0), c(0.0), c(0.0), c(0.0),
            c(0.0), c(0.0), c(0.0), c(0.0),
            c(0.0), c(0.0), c(0.0)
        );
        NoiseChunk chunk1 = overworldChunk();
        NoiseChunk chunk2 = overworldChunk();
        Aquifer a1 = Aquifer.create(chunk1, 0, 0, router, randomFactory(42L), OVERWORLD.minY(), OVERWORLD.height(), vanillaPicker());
        Aquifer a2 = Aquifer.create(chunk2, 0, 0, router, randomFactory(99L), OVERWORLD.minY(), OVERWORLD.height(), vanillaPicker());

        int diffs = 0;
        for (int y = -60; y < 80; y += 2) {
            DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(5, y, 7);
            if (a1.computeSubstance(ctx, -1.0) != a2.computeSubstance(ctx, -1.0)) {
                diffs++;
            }
        }
        assertTrue(diffs > 0, "different seeds should diverge somewhere");
    }

    // ---------------------------------------------------------------- density

    @Test
    void solidDensityReturnsNullAndResetsSchedule() {
        NoiseChunk chunk = overworldChunk();
        Aquifer aquifer = Aquifer.create(chunk, 0, 0, allConstantRouter(0.0), randomFactory(42L), OVERWORLD.minY(), OVERWORLD.height(), vanillaPicker());
        DensityFunction.SinglePointContext ctx = new DensityFunction.SinglePointContext(0, 0, 0);
        assertNull(aquifer.computeSubstance(ctx, 5.0));
        assertFalse(aquifer.shouldScheduleFluidUpdate());
    }

    // ---------------------------------------------------------- fluid at y

    @Test
    void fluidBelowSurfaceOnly() {
        // floodedness=1.0 → d1 > 0 → k = global fluid level (63): water fills
        // below 63, lava below -54 (global picker), air above.
        NoiseRouter router = new NoiseRouter(
            c(0.0), c(1.0), c(0.0), c(0.0),
            c(0.0), c(0.0), c(0.0), c(0.0),
            c(0.0), c(0.0), c(0.0), c(0.0),
            c(0.0), c(0.0), c(0.0)
        );
        NoiseChunk chunk = overworldChunk();
        Aquifer aquifer = Aquifer.create(chunk, 0, 0, router, randomFactory(42L), OVERWORLD.minY(), OVERWORLD.height(), vanillaPicker());

        DensityFunction.SinglePointContext lava = new DensityFunction.SinglePointContext(3, -60, 4);
        DensityFunction.SinglePointContext water = new DensityFunction.SinglePointContext(3, 0, 4);
        DensityFunction.SinglePointContext air = new DensityFunction.SinglePointContext(3, 100, 4);

        assertSame(FluidKind.LAVA, aquifer.computeSubstance(lava, -1.0));
        assertSame(FluidKind.WATER, aquifer.computeSubstance(water, -1.0));
        // above surface the aquifer must NOT produce water/lava
        FluidKind above = aquifer.computeSubstance(air, -1.0);
        assertTrue(above == null || above == FluidKind.AIR,
            "above surface should be null or AIR, got " + above);
    }

    // ------------------------------------------------------ preliminary surface

    @Test
    void preliminarySurfaceLevelReturnsChunkTopForHighDensity() {
        NoiseChunk chunk = overworldChunk();
        chunk.setInitialDensityNoJaggedness(c(0.5)); // 0.5 > 0.390625 everywhere
        // minY=-64, height=384 → top scan starts at 320
        assertEquals(320, chunk.preliminarySurfaceLevel(0, 0));
    }

    @Test
    void preliminarySurfaceLevelCachesPerColumn() {
        NoiseChunk chunk = overworldChunk();
        chunk.setInitialDensityNoJaggedness(c(0.5));
        int first = chunk.preliminarySurfaceLevel(4, 8);
        int second = chunk.preliminarySurfaceLevel(4, 8);
        assertEquals(first, second);
    }
}
