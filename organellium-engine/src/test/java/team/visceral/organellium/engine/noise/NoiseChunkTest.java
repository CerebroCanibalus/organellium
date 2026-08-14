package team.visceral.organellium.engine.noise;

import org.junit.jupiter.api.Test;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * NoiseChunk fused-interpolation tests.
 *
 * <p>The strongest checks: for a constant function the trilinear interpolation
 * is lossless (every interpolated sample equals the constant exactly), and for
 * a linear function it reproduces the function (within float rounding). Both
 * validate the slice buffers, the cell-corner selection and the vanilla loop
 * order (Y plane, then Z, then X).</p>
 */
class NoiseChunkTest {

    private static final NoiseSettings OVERWORLD = NoiseSettings.OVERWORLD_NOISE_SETTINGS;

    /** A linear density function (exact for trilinear interpolation). */
    private static DensityFunction linear() {
        return new DensityFunction.SimpleFunction() {
            @Override
            public double compute(DensityFunction.FunctionContext c) {
                return 3.0 * c.blockX() - 2.0 * c.blockY() + 5.0 * c.blockZ() + 7.0;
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
    }

    /** Run the vanilla chunk loop for a wrapped interpolated function; returns
     *  the max |error| against {@code expected(x,y,z)} and the mismatch count. */
    private static long[] runLoop(NoiseChunk chunk, DensityFunction wrapped,
                                  java.util.function.DoubleSupplier expectedAtCurrent) {
        long[] result = new long[2]; // [mismatches, maxErr bits?]
        double[] maxErr = new double[1];
        int[] mismatches = new int[1];
        chunk.initializeForFirstCellX();
        for (int cellX = 0; cellX < chunk.cellCountXZ; cellX++) {
            chunk.advanceCellX(cellX);
            int cellStartX = cellX * chunk.cellWidth;
            for (int cellZ = 0; cellZ < chunk.cellCountXZ; cellZ++) {
                int cellStartZ = cellZ * chunk.cellWidth;
                for (int cellY = 0; cellY < chunk.cellCountY; cellY++) {
                    chunk.selectCellYZ(cellY, cellZ);
                    int cellStartY = (cellY + chunk.cellNoiseMinY) * chunk.cellHeight;
                    // MC order: Y DESC (cellHeight-1..0), then X, then Z inner.
                    for (int y = chunk.cellHeight - 1; y >= 0; y--) {
                        chunk.updateForY(cellStartY + y, (double) y / chunk.cellHeight);
                        for (int x = 0; x < chunk.cellWidth; x++) {
                            chunk.updateForX(cellStartX + x, (double) x / chunk.cellWidth);
                            for (int z = 0; z < chunk.cellWidth; z++) {
                                chunk.updateForZ(cellStartZ + z, (double) z / chunk.cellWidth);
                                double actual = wrapped.compute(chunk);
                                double expected = expectedAtCurrent.getAsDouble();
                                double err = Math.abs(actual - expected);
                                if (err > maxErr[0]) {
                                    maxErr[0] = err;
                                }
                                if (err > 1e-6) {
                                    mismatches[0]++;
                                }
                            }
                        }
                    }
                }
            }
            // MC: after each X cell, the next slice becomes the current one.
            chunk.swapSlices();
        }
        chunk.stopInterpolation();
        result[0] = mismatches[0];
        result[1] = Double.doubleToLongBits(maxErr[0]);
        return result;
    }

    private static double expectedLinear(int x, int y, int z) {
        return 3.0 * x - 2.0 * y + 5.0 * z + 7.0;
    }

    @Test
    void constantFunctionInterpolatesExactly() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.interpolated(DensityFunctions.constant(3.5)));
        chunk.initializeForFirstCellX();
        int checked = 0;
        for (int cellX = 0; cellX < chunk.cellCountXZ; cellX++) {
            chunk.advanceCellX(cellX);
            int cellStartX = cellX * chunk.cellWidth;
            for (int cellZ = 0; cellZ < chunk.cellCountXZ; cellZ++) {
                int cellStartZ = cellZ * chunk.cellWidth;
                for (int cellY = 0; cellY < chunk.cellCountY; cellY++) {
                    chunk.selectCellYZ(cellY, cellZ);
                    int cellStartY = (cellY + chunk.cellNoiseMinY) * chunk.cellHeight;
                    for (int y = chunk.cellHeight - 1; y >= 0; y--) {
                        chunk.updateForY(cellStartY + y, (double) y / chunk.cellHeight);
                        for (int x = 0; x < chunk.cellWidth; x++) {
                            chunk.updateForX(cellStartX + x, (double) x / chunk.cellWidth);
                            for (int z = 0; z < chunk.cellWidth; z++) {
                                chunk.updateForZ(cellStartZ + z, (double) z / chunk.cellWidth);
                                assertEquals(3.5, wrapped.compute(chunk),
                                        "constant exact at cell=" + cellX + "," + cellY + "," + cellZ
                                                + " point=" + (cellStartX + x) + "," + (cellStartY + y) + "," + (cellStartZ + z));
                                checked++;
                            }
                        }
                    }
                }
            }
            chunk.swapSlices();
        }
        chunk.stopInterpolation();
        assertEquals(16 * 384 * 16, checked, "every block of the chunk column");
    }

    @Test
    void linearFunctionReproducesExactlyWithinRounding() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.interpolated(linear()));
        long[] result = runLoop(chunk, wrapped, () -> {
            // The loop leaves inCellX/Y/Z as the last block; recompute from the
            // chunk's exposed cell-start fields for a robust assertion.
            int x = chunk.cellStartBlockX + chunk.inCellX;
            int y = chunk.cellStartBlockY + chunk.inCellY;
            int z = chunk.cellStartBlockZ + chunk.inCellZ;
            return expectedLinear(x, y, z);
        });
        assertEquals(0, result[0], "no block may deviate from the linear function");
        assertTrue(Double.longBitsToDouble(result[1]) < 1e-6, "max error tiny");
    }

    @Test
    void forIndexMapsVanillaOrder() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        // cellWidth=4, cellHeight=8: idx -> z=mod4, x=mod(j,4), y=7-floorDiv(j,4), j=div(idx,4)
        chunk.forIndex(0);
        assertEquals(0, chunk.inCellX);
        assertEquals(7, chunk.inCellY);
        assertEquals(0, chunk.inCellZ);
        chunk.forIndex(3);
        assertEquals(0, chunk.inCellX);
        assertEquals(7, chunk.inCellY);
        assertEquals(3, chunk.inCellZ);
        chunk.forIndex(4);
        assertEquals(1, chunk.inCellX);
        assertEquals(7, chunk.inCellY);
        assertEquals(0, chunk.inCellZ);
        chunk.forIndex(16); // j=4 -> x=mod(4,4)=0, y=7-div(4,4)=6
        assertEquals(0, chunk.inCellX);
        assertEquals(6, chunk.inCellY);
        assertEquals(0, chunk.inCellZ);
        chunk.forIndex(127); // j=31 -> x=mod(31,4)=3, y=7-div(31,4)=0, z=mod(127,4)=3
        assertEquals(3, chunk.inCellX);
        assertEquals(0, chunk.inCellY);
        assertEquals(3, chunk.inCellZ);
    }

    @Test
    void fillAllDirectlyFollowsVanillaOrder() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        double[] array = new double[chunk.cellWidth * chunk.cellWidth * chunk.cellHeight];
        chunk.fillAllDirectly(array, new DensityFunction.SimpleFunction() {
            @Override
            public double compute(DensityFunction.FunctionContext c) {
                return c.blockX() * 10000.0 + c.blockY() * 100.0 + c.blockZ();
            }

            @Override
            public double minValue() {
                return 0.0;
            }

            @Override
            public double maxValue() {
                return 0.0;
            }
        });
        // Order: y from cellHeight-1 down to 0, x 0..cellWidth-1, z 0..cellWidth-1.
        int idx = 0;
        for (int y = chunk.cellHeight - 1; y >= 0; y--) {
            for (int x = 0; x < chunk.cellWidth; x++) {
                for (int z = 0; z < chunk.cellWidth; z++) {
                    assertEquals(x * 10000.0 + y * 100.0 + z, array[idx++], "cell fill order (Y desc, X, Z)");
                }
            }
        }
        assertEquals(array.length, idx);
    }

    @Test
    void wrapMarkerInterpolatedCreatesInterpolator() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        assertTrue(chunk.interpolators.isEmpty());
        DensityFunction df = DensityFunctions.interpolated(linear());
        DensityFunction wrapped = chunk.wrap(df);
        assertEquals(1, chunk.interpolators.size(), "interpolator registered in the chunk");
        assertSame(chunk.interpolators.get(0), wrapped, "wrap returns the interpolator");
        assertSame(chunk.interpolators.get(0), chunk.wrap(df), "wrap is memoized for the same instance");
        assertTrue(chunk.interpolators.get(0) instanceof NoiseChunk.NoiseInterpolator);
    }

    @Test
    void wrapBeardifierMarkerReturnsChunkBeardifier() {
        DensityFunctions.BeardifierOrMarker beardifier = DensityFunctions.BeardifierMarker.INSTANCE;
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, beardifier);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.BeardifierMarker.INSTANCE);
        assertSame(beardifier, wrapped, "marker is replaced by the chunk's beardifier");
        assertEquals(0.0, wrapped.compute(new DensityFunction.SinglePointContext(0, 0, 0)));
    }

    @Test
    void cacheAllInCellHitsInsideCellAndFallsBackOutside() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.cacheAllInCell(linear()));
        assertEquals(1, chunk.cellCaches.size(), "cell cache registered");

        // select a cell; the cache is filled inside selectCellYZ (fillingCell
        // is true only during the fill, false afterwards - as in MC).
        int cellY = 10;
        int cellZ = 2;
        chunk.initializeForFirstCellX();
        chunk.selectCellYZ(cellY, cellZ);
        assertFalse(chunk.fillingCell, "selectCellYZ restores fillingCell=false");
        assertEquals((cellY + chunk.cellNoiseMinY) * chunk.cellHeight, chunk.cellStartBlockY);
        assertEquals((0 + cellZ) * chunk.cellWidth, chunk.cellStartBlockZ);

        // inside the cell -> cached value (== linear at that point)
        chunk.updateForY(chunk.cellStartBlockY, 0.0);
        chunk.updateForX(chunk.cellStartBlockX, 0.0);
        chunk.updateForZ(chunk.cellStartBlockZ, 0.0);
        int x = chunk.cellStartBlockX;
        int y = chunk.cellStartBlockY;
        int z = chunk.cellStartBlockZ;
        assertEquals(expectedLinear(x, y, z), wrapped.compute(chunk), 1e-9, "cached cell value");

        // outside the cell (inCellZ out of range) -> direct fill
        chunk.inCellZ = chunk.cellWidth + 5;
        assertEquals(expectedLinear(chunk.cellStartBlockX + chunk.inCellX,
                        chunk.cellStartBlockY + chunk.inCellY,
                        chunk.cellStartBlockZ + chunk.inCellZ),
                wrapped.compute(chunk), 1e-9, "fallback to direct evaluation");
        chunk.stopInterpolation();
    }

    @Test
    void cacheOnceCachesPerInterpolationCounter() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.cacheOnce(linear()));
        chunk.initializeForFirstCellX();
        chunk.selectCellYZ(0, 0);
        chunk.updateForY(chunk.cellStartBlockY, 0.0);
        chunk.updateForX(chunk.cellStartBlockX, 0.0);
        chunk.updateForZ(chunk.cellStartBlockZ, 0.0);
        double first = wrapped.compute(chunk);
        double second = wrapped.compute(chunk);
        assertEquals(first, second, "same interpolation counter -> same cached value");
        // force a new interpolation counter via updateForZ
        chunk.updateForZ(chunk.cellStartBlockZ + 1, 0.25);
        chunk.updateForX(chunk.cellStartBlockX, 0.0);
        assertEquals(expectedLinear(chunk.cellStartBlockX + chunk.inCellX,
                        chunk.cellStartBlockY + chunk.inCellY,
                        chunk.cellStartBlockZ + chunk.inCellZ),
                wrapped.compute(chunk), 1e-9, "new counter recomputes");
        chunk.stopInterpolation();
    }

    @Test
    void flatCachePrecomputesMeshTable() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.flatCache(linear()));
        // The table is 5x5 (noiseSizeXZ=4) over quart positions; a point at the
        // chunk origin (quart 0) hits the table.
        assertEquals(expectedLinear(0, 0, 0), wrapped.compute(new DensityFunction.SinglePointContext(0, 0, 0)), 1e-9);
        assertEquals(expectedLinear(4, 0, 4), wrapped.compute(new DensityFunction.SinglePointContext(4, 0, 4)), 1e-9,
                "quart 1,1 -> table cell");
        // outside the mesh -> direct fill
        assertEquals(expectedLinear(100, 0, 100),
                wrapped.compute(new DensityFunction.SinglePointContext(100, 0, 100)), 1e-9);
    }

    @Test
    void interpolationDoubleStartThrows() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        chunk.initializeForFirstCellX();
        assertThrows(IllegalStateException.class, chunk::initializeForFirstCellX);
        chunk.stopInterpolation();
        assertThrows(IllegalStateException.class, chunk::stopInterpolation);
    }

    @Test
    void samplingInterpolatorOutsideLoopThrows() {
        NoiseChunk chunk = NoiseChunk.forChunk(OVERWORLD, 0, 0, DensityFunctions.BeardifierMarker.INSTANCE);
        DensityFunction wrapped = chunk.wrap(DensityFunctions.interpolated(linear()));
        assertThrows(IllegalStateException.class, () -> wrapped.compute(chunk),
                "NoiseInterpolator.compute(this) outside the interpolation loop");
        assertNotNull(wrapped);
    }
}
