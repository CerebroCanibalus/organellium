package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Tests for {@link SkyLightPropagator} and {@link BlockLightPropagator} — Engine F8
 * capa 3 (Light Engine). Invariants: sunlight falls to the surface, opaque blocks
 * cut the column, partial blocks attenuate, block light floods by BFS, and border
 * stencils stitch light across region boundaries.
 */
class LightPropagatorTest {

    /** Empty world (all transparent). */
    private static SimpleLightLevels empty() {
        return new SimpleLightLevels();
    }

    /** World with an opaque wall (lightBlock 15) at a single position. */
    private static SimpleLightLevels withOpaque(int x, int y, int z) {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        map.put(SimpleLightLevels.key(x, y, z), 15);
        return new SimpleLightLevels(map);
    }

    @Test
    void skyFallsToBottomOfOpenColumn() {
        SimpleLightLevels levels = empty();
        int changed = SkyLightPropagator.propagateColumn(levels, 0, 0, 10, 0);
        assertEquals(11, changed, "every block from y=10..0 changes");
        for (int y = 0; y <= 10; y++) {
            assertEquals(15, levels.sky(0, y, 0), "sky 15 at y=" + y);
        }
    }

    @Test
    void opaqueBlockCutsColumn() {
        SimpleLightLevels levels = withOpaque(0, 5, 0);
        SkyLightPropagator.propagateColumn(levels, 0, 0, 10, 0);
        // Above the opaque: full sunlight.
        for (int y = 6; y <= 10; y++) {
            assertEquals(15, levels.sky(0, y, 0));
        }
        // The opaque block itself and everything below: dark.
        for (int y = 0; y <= 5; y++) {
            assertEquals(0, levels.sky(0, y, 0), "dark at y=" + y);
        }
    }

    @Test
    void partialBlockAttenuatesSky() {
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        map.put(SimpleLightLevels.key(0, 5, 0), 4); // lightBlock 4 (e.g. water/leaf)
        SimpleLightLevels levels = new SimpleLightLevels(map);
        SkyLightPropagator.propagateColumn(levels, 0, 0, 10, 0);
        // Above the block: 15. The block: 15-4=11. Below: 11 (transparent continues).
        assertEquals(15, levels.sky(0, 10, 0));
        assertEquals(11, levels.sky(0, 5, 0));
        assertEquals(11, levels.sky(0, 3, 0));
    }

    @Test
    void blockLightFloodsFromSource() {
        SimpleLightLevels levels = empty();
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 15));
        assertEquals(15, levels.block(5, 5, 5));
        assertEquals(14, levels.block(6, 5, 5));
        assertEquals(13, levels.block(7, 5, 5));
        assertEquals(12, levels.block(8, 5, 5));
        // (10,10,10) is exactly Manhattan distance 15 from the source -> 0.
        assertEquals(0, levels.block(10, 10, 10), "beyond range stays dark");
    }

    @Test
    void blockLightDoesNotCrossOpaqueWall() {
        // A full opaque wall at x=6 (all y,z in the region) blocks the light entirely.
        Long2IntOpenHashMap map = new Long2IntOpenHashMap();
        for (int y = 0; y <= 10; y++) {
            for (int z = 0; z <= 10; z++) {
                map.put(SimpleLightLevels.key(6, y, z), 15);
            }
        }
        SimpleLightLevels levels = new SimpleLightLevels(map);
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 15));
        // Source side lit; the wall absorbs all; far side stays dark.
        assertEquals(15, levels.block(5, 5, 5));
        assertEquals(0, levels.block(6, 5, 5), "opaque wall absorbs all");
        assertEquals(0, levels.block(7, 5, 5), "light must not cross a full wall");
        assertEquals(0, levels.block(8, 5, 5));
    }

    @Test
    void borderStencilStitchesAcrossRegions() {
        // Region A = [0..9], region B = [10..19]. A has a strong source at x=0.
        SimpleLightLevels levels = empty();
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 9, 9, 9,
                new LightSource(0, 5, 5, 15));

        // Region B alone: no sources -> completely dark.
        assertEquals(0, levels.block(10, 5, 5));

        // Stitch the boundary at x=10 from region A's light at x=9.
        BlockLightPropagator.propagateBorder(levels, 0, false, 10,
                10, 0, 0, 19, 9, 9);
        // Light from A (at x=9, ~6) crosses into B at x=10 (~5) and floods further.
        assertTrue(levels.block(10, 5, 5) > 0, "B's boundary should receive A's light");
        assertTrue(levels.block(11, 5, 5) <= levels.block(10, 5, 5),
                "light must not increase away from the boundary");
    }

    @Test
    void sourceOutsideRegionIsIgnored() {
        SimpleLightLevels levels = empty();
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 5, 5, 5,
                new LightSource(50, 50, 50, 15));
        assertEquals(0, levels.block(0, 0, 0), "out-of-region source must be ignored");
    }

    @Test
    void sourceLevelIsNotExceeded() {
        SimpleLightLevels levels = empty();
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 15));
        assertEquals(15, levels.block(5, 5, 5));
        // A lower-level second source at the same position must not raise the level.
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 8));
        assertEquals(15, levels.block(5, 5, 5), "existing higher light wins");
    }

    @Test
    void zeroLevelSourceDoesNothing() {
        SimpleLightLevels levels = empty();
        BlockLightPropagator.propagateRegion(levels, 0, 0, 0, 10, 10, 10,
                new LightSource(5, 5, 5, 0));
        assertEquals(0, levels.block(5, 5, 5));
    }
}
