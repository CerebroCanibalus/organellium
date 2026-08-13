package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Equivalence tests: {@link WlpBlockLightPropagator} must produce EXACTLY the same
 * light field as the scalar {@link BlockLightPropagator} on full 16×16×16 regions.
 *
 * <p>This is the safety net for the WLP integration — any bit trick that changes
 * semantics fails here. Also covers the delegate path (non-16-wide X) and the
 * light engine invariants from {@link LightPropagatorTest}.</p>
 */
class WlpBlockLightPropagatorTest {

    private static final int N = 16;

    private static Long2IntOpenHashMap opacityMap() {
        return new Long2IntOpenHashMap();
    }

    private static void setOpaque(Long2IntOpenHashMap map, int x, int y, int z) {
        map.put(SimpleLightLevels.key(x, y, z), 15);
    }

    /** Builds two identical worlds (scalar vs wlp) and asserts the results match. */
    private static void assertSameResult(Long2IntOpenHashMap opacityMap,
                                         LightSource... sources) {
        SimpleLightLevels scalar = new SimpleLightLevels(new Long2IntOpenHashMap(opacityMap));
        SimpleLightLevels wlp = new SimpleLightLevels(new Long2IntOpenHashMap(opacityMap));

        BlockLightPropagator.propagateRegion(scalar, 0, 0, 0, N - 1, N - 1, N - 1, sources);
        WlpBlockLightPropagator.propagateRegion(wlp, 0, 0, 0, N - 1, N - 1, N - 1, sources);

        for (int x = 0; x < N; x++) {
            for (int y = 0; y < N; y++) {
                for (int z = 0; z < N; z++) {
                    assertEquals(scalar.block(x, y, z), wlp.block(x, y, z),
                            "block mismatch at " + x + "," + y + "," + z);
                }
            }
        }
    }

    @Test
    void singleSourceFloodsIdentically() {
        assertSameResult(opacityMap(), new LightSource(8, 8, 8, 15));
    }

    @Test
    void sourceAtCornerFloodsIdentically() {
        assertSameResult(opacityMap(), new LightSource(0, 0, 0, 15));
    }

    @Test
    void multipleSourcesMatch() {
        assertSameResult(opacityMap(),
                new LightSource(3, 5, 7, 15),
                new LightSource(12, 10, 4, 12),
                new LightSource(7, 2, 11, 14));
    }

    @Test
    void weakSourceDoesNotRaiseExistingLight() {
        // Strong source first, then a weaker one must not change anything.
        SimpleLightLevels levels = new SimpleLightLevels(opacityMap());
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, N - 1, N - 1, N - 1,
                new LightSource(8, 8, 8, 15));
        long before = levels.block(8, 8, 8);

        WlpBlockLightPropagator.propagateRegion(levels, 0, 0, 0, N - 1, N - 1, N - 1,
                new LightSource(8, 8, 8, 5));
        assertEquals(15, before);
        assertEquals(15, levels.block(8, 8, 8), "weak source must not lower light");
    }

    @Test
    void opaqueWallBlocksWlpIdentically() {
        // A full wall at x=7 (all y,z) blocks light to the far side, same as scalar.
        Long2IntOpenHashMap map = opacityMap();
        for (int y = 0; y < N; y++) {
            for (int z = 0; z < N; z++) {
                setOpaque(map, 7, y, z);
            }
        }
        assertSameResult(map, new LightSource(3, 8, 8, 15));
    }

    @Test
    void randomOpacityPatternMatches() {
        // Deterministic pseudo-random opacity: solid block of partial opacities.
        Long2IntOpenHashMap map = opacityMap();
        long seed = 0x12345678L;
        for (int x = 0; x < N; x++) {
            for (int y = 0; y < N; y++) {
                for (int z = 0; z < N; z++) {
                    seed ^= seed << 13;
                    seed ^= seed >>> 7;
                    seed ^= seed << 17;
                    int opacity = (int) (seed & 0xF); // 0-15 partial opacity
                    map.put(SimpleLightLevels.key(x, y, z), opacity);
                }
            }
        }
        assertSameResult(map,
                new LightSource(8, 8, 8, 15),
                new LightSource(2, 3, 4, 10));
    }

    @Test
    void nonSixteenWideDelegatesToScalar() {
        // Region width != 16 must produce the same result via the delegate path.
        SimpleLightLevels scalar = new SimpleLightLevels(opacityMap());
        SimpleLightLevels wlp = new SimpleLightLevels(opacityMap());

        BlockLightPropagator.propagateRegion(scalar, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 15));
        WlpBlockLightPropagator.propagateRegion(wlp, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 15));

        for (int x = 0; x <= 10; x++) {
            for (int y = 0; y <= 10; y++) {
                for (int z = 0; z <= 10; z++) {
                    assertEquals(scalar.block(x, y, z), wlp.block(x, y, z),
                            "delegate mismatch at " + x + "," + y + "," + z);
                }
            }
        }
    }

    @Test
    void sourceOutsideRegionIsIgnored() {
        SimpleLightLevels levels = new SimpleLightLevels(opacityMap());
        WlpBlockLightPropagator.propagateRegion(levels, 0, 0, 0, N - 1, N - 1, N - 1,
                new LightSource(50, 50, 50, 15));
        assertEquals(0, levels.block(0, 0, 0));
    }

    @Test
    void zeroLevelSourceDoesNothing() {
        SimpleLightLevels levels = new SimpleLightLevels(opacityMap());
        WlpBlockLightPropagator.propagateRegion(levels, 0, 0, 0, N - 1, N - 1, N - 1,
                new LightSource(8, 8, 8, 0));
        assertEquals(0, levels.block(8, 8, 8));
    }
}
