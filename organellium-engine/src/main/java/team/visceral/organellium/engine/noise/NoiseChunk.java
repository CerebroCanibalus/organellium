package team.visceral.organellium.engine.noise;

import team.visceral.organellium.engine.func.Blender;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DensityFunctions;
import team.visceral.organellium.engine.func.Mth;
import team.visceral.organellium.engine.func.node.Marker;
import team.visceral.organellium.engine.func.node.MarkerOrMarked;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Port of MC's {@code NoiseChunk} (1.21.1) - the fused noise interpolation of
 * a 16x16 chunk column, bit-exact against the vanilla loop.
 *
 * <p>This is the pure-motor core: it owns the 4x8x4-cell mesh, the slice
 * buffers and the per-cell caches that the {@link NoiseInterpolator} samples.
 * It does NOT do aquifers, ore veins or block state rules (those need pieces
 * that the bridge supplies at 8.3 integration time) and always uses an empty
 * blender (new worlds).</p>
 *
 * <p>Usage mirrors the vanilla generator loop:</p>
 * <pre>{@code
 * NoiseChunk chunk = NoiseChunk.forChunk(settings, chunkMinX, chunkMinZ,
 *         DensityFunctions.BeardifierMarker.INSTANCE);
 * DensityFunction wrapped = chunk.wrap(routerDensityFunction);
 * chunk.initializeForFirstCellX();
 * for (int cellX = 0; cellX < chunk.cellCountXZ; cellX++) {
 *     chunk.advanceCellX(cellX);
 *     for (int cellZ = 0; cellZ < chunk.cellCountXZ; cellZ++) {
 *         for (int cellY = 0; cellY < chunk.cellCountY; cellY++) {
 *             chunk.selectCellYZ(cellY, cellZ);
 *             for (int y = ...; ...; y++) {
 *                 chunk.updateForY(y, (y - chunk.cellStartBlockY) / (double) chunk.cellHeight);
 *                 for (int z = ...; ...; z++) {
 *                     chunk.updateForZ(z, (z - chunk.cellStartBlockZ) / (double) chunk.cellWidth);
 *                     for (int x = ...; ...; x++) {
 *                         chunk.updateForX(x, (x - chunk.cellStartBlockX) / (double) chunk.cellWidth);
 *                         double density = wrapped.compute(chunk);
 *                     }
 *                 }
 *             }
 *         }
 *     }
 * }
 * chunk.stopInterpolation();
 * }</pre>
 */
// [DELTA] - F8.1: NoiseChunk (interpolacion fusionada) del motor funcional.
public class NoiseChunk implements DensityFunction.ContextProvider, DensityFunction.FunctionContext {
    private final NoiseSettings noiseSettings;
    /** Cells per chunk on X/Z ({@code 16 / cellWidth}); 4 for the overworld. */
    final int cellCountXZ;
    /** Cells on Y ({@code height / cellHeight}); 48 for the overworld. */
    final int cellCountY;
    /** First cell Y in cell coordinates ({@code floorDiv(minY, cellHeight)}). */
    final int cellNoiseMinY;
    private final int firstCellX;
    private final int firstCellZ;
    final int firstNoiseX;
    final int firstNoiseZ;
    final List<NoiseInterpolator> interpolators;
    final List<CacheAllInCell> cellCaches;
    private final Map<DensityFunction, DensityFunction> wrapped = new HashMap<>();
    private final DensityFunctions.BeardifierOrMarker beardifier;
    /** MC {@code initialDensityNoJaggedness} — used by {@link #preliminarySurfaceLevel}. */
    private DensityFunction initialDensityNoJaggedness;
    /** MC {@code preliminarySurfaceLevel} cache (ColumnPos → level), fastutil Long2Int. */
    private final it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap preliminarySurfaceLevelCache = new it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap();
    final int noiseSizeXZ;
    final int cellWidth;
    final int cellHeight;
    boolean interpolating;
    boolean fillingCell;
    int cellStartBlockX;
    int cellStartBlockY;
    int cellStartBlockZ;
    int inCellX;
    int inCellY;
    int inCellZ;
    long interpolationCounter;
    long arrayInterpolationCounter;
    int arrayIndex;

    private final DensityFunction.ContextProvider sliceFillingContextProvider = new DensityFunction.ContextProvider() {
        @Override
        public DensityFunction.FunctionContext forIndex(int index) {
            NoiseChunk.this.cellStartBlockY = (index + NoiseChunk.this.cellNoiseMinY) * NoiseChunk.this.cellHeight;
            NoiseChunk.this.interpolationCounter++;
            NoiseChunk.this.inCellY = 0;
            NoiseChunk.this.arrayIndex = index;
            return NoiseChunk.this;
        }

        @Override
        public void fillAllDirectly(double[] array, DensityFunction df) {
            for (int i2 = 0; i2 < NoiseChunk.this.cellCountY + 1; i2++) {
                NoiseChunk.this.cellStartBlockY = (i2 + NoiseChunk.this.cellNoiseMinY) * NoiseChunk.this.cellHeight;
                NoiseChunk.this.interpolationCounter++;
                NoiseChunk.this.inCellY = 0;
                NoiseChunk.this.arrayIndex = i2;
                array[i2] = df.compute(NoiseChunk.this);
            }
        }
    };

    /** MC {@code forChunk} - a full 16x16 chunk column at the given min block coords. */
    public static NoiseChunk forChunk(
        NoiseSettings settings,
        int chunkMinBlockX,
        int chunkMinBlockZ,
        DensityFunctions.BeardifierOrMarker beardifier
    ) {
        int i = 16 / settings.getCellWidth();
        return new NoiseChunk(i, chunkMinBlockX, chunkMinBlockZ, settings, beardifier);
    }

    public NoiseChunk(
        int cellCountXZ,
        int firstBlockX,
        int firstBlockZ,
        NoiseSettings settings,
        DensityFunctions.BeardifierOrMarker beardifier
    ) {
        this.noiseSettings = settings;
        this.cellWidth = settings.getCellWidth();
        this.cellHeight = settings.getCellHeight();
        this.cellCountXZ = cellCountXZ;
        this.cellCountY = Math.floorDiv(settings.height(), this.cellHeight);
        this.cellNoiseMinY = Math.floorDiv(settings.minY(), this.cellHeight);
        this.firstCellX = Math.floorDiv(firstBlockX, this.cellWidth);
        this.firstCellZ = Math.floorDiv(firstBlockZ, this.cellWidth);
        this.interpolators = new ArrayList<>();
        this.cellCaches = new ArrayList<>();
        this.firstNoiseX = QuartPos.fromBlock(firstBlockX);
        this.firstNoiseZ = QuartPos.fromBlock(firstBlockZ);
        this.noiseSizeXZ = QuartPos.fromBlock(cellCountXZ * this.cellWidth);
        this.beardifier = beardifier;
    }


    /** Cell width in blocks ({@code noiseSizeHorizontal * 4}); 4 for the overworld. */
    public int cellWidth() {
        return this.cellWidth;
    }

    /** Cell height in blocks ({@code noiseSizeVertical * 4}); 8 for the overworld. */
    public int cellHeight() {
        return this.cellHeight;
    }

    /** Cells per chunk on X/Z ({@code 16 / cellWidth}). */
    public int cellCountXZ() {
        return this.cellCountXZ;
    }

    /** Cells on Y ({@code height / cellHeight}). */
    public int cellCountY() {
        return this.cellCountY;
    }

    /** First cell Y in cell coordinates ({@code floorDiv(minY, cellHeight)}). */
    public int cellNoiseMinY() {
        return this.cellNoiseMinY;
    }

    /** First cell X in cell coordinates. */
    public int firstCellX() {
        return this.firstCellX;
    }

    /** First cell Z in cell coordinates. */
    public int firstCellZ() {
        return this.firstCellZ;
    }

    @Override
    public int blockX() {
        return this.cellStartBlockX + this.inCellX;
    }

    @Override
    public int blockY() {
        return this.cellStartBlockY + this.inCellY;
    }

    @Override
    public int blockZ() {
        return this.cellStartBlockZ + this.inCellZ;
    }

    @Override
    public Blender getBlender() {
        // The engine is always a new world: blending is the AST identity.
        return Blender.empty();
    }

    /** Sets the router's {@code initialDensityWithoutJaggedness} DF, needed by
     *  {@link #preliminarySurfaceLevel} and the aquifer. Port of the assignment
     *  MC does in the NoiseChunk constructor ({@code noiserouter1.initialDensityWithoutJaggedness()}). */
    public void setInitialDensityNoJaggedness(DensityFunction df) {
        this.initialDensityNoJaggedness = df;
    }

    /** MC {@code preliminarySurfaceLevel(x, z)} — cached per ColumnPos (the
     *  first Y at or above minY where initialDensityWithoutJaggedness > 0.390625).
     *  ColumnPos packing is identical to ChunkPosUtil.asLong (verified 1.21.1). */
    public int preliminarySurfaceLevel(int x, int z) {
        int i = QuartPos.toBlock(QuartPos.fromBlock(x));
        int j = QuartPos.toBlock(QuartPos.fromBlock(z));
        return this.preliminarySurfaceLevelCache.computeIfAbsent(
            ChunkPosUtil.asLong(i, j), this::computePreliminarySurfaceLevel
        );
    }

    private int computePreliminarySurfaceLevel(long columnPos) {
        int x = (int) (columnPos & 0xFFFFFFFFL);
        int z = (int) ((columnPos >>> 32) & 0xFFFFFFFFL);
        int minY = this.noiseSettings.minY();

        for (int y = minY + this.noiseSettings.height(); y >= minY; y -= this.cellHeight) {
            if (this.initialDensityNoJaggedness.compute(new DensityFunction.SinglePointContext(x, y, z)) > 0.390625) {
                return y;
            }
        }

        return Integer.MAX_VALUE;
    }

    /** MC {@code fillSlice} - fill one X slice (all Z columns) of every interpolator. */
    private void fillSlice(boolean useSlice0, int xSlice) {
        this.cellStartBlockX = xSlice * this.cellWidth;
        this.inCellX = 0;

        for (int i = 0; i < this.cellCountXZ + 1; i++) {
            int j = this.firstCellZ + i;
            this.cellStartBlockZ = j * this.cellWidth;
            this.inCellZ = 0;
            this.arrayInterpolationCounter++;

            for (NoiseChunk.NoiseInterpolator interpolator : this.interpolators) {
                double[] slice = (useSlice0 ? interpolator.slice0 : interpolator.slice1)[i];
                interpolator.fillArray(slice, this.sliceFillingContextProvider);
            }
        }

        this.arrayInterpolationCounter++;
    }

    /** MC {@code initializeForFirstCellX} - fill slice0 for the first cell. */
    public void initializeForFirstCellX() {
        if (this.interpolating) {
            throw new IllegalStateException("Staring interpolation twice");
        }
        this.interpolating = true;
        this.interpolationCounter = 0L;
        this.fillSlice(true, this.firstCellX);
    }

    /** MC {@code advanceCellX} - fill slice1 for the next cell and move. */
    public void advanceCellX(int cellX) {
        this.fillSlice(false, this.firstCellX + cellX + 1);
        this.cellStartBlockX = (this.firstCellX + cellX) * this.cellWidth;
    }

    /** MC {@code forIndex} - map a flat index to in-cell coords (vanilla order). */
    @Override
    public NoiseChunk forIndex(int index) {
        int i = Math.floorMod(index, this.cellWidth);
        int j = Math.floorDiv(index, this.cellWidth);
        int k = Math.floorMod(j, this.cellWidth);
        int l = this.cellHeight - 1 - Math.floorDiv(j, this.cellWidth);
        this.inCellX = k;
        this.inCellY = l;
        this.inCellZ = i;
        this.arrayIndex = index;
        return this;
    }

    /** MC {@code fillAllDirectly} - fill the whole cell (Y desc, then X, then Z). */
    @Override
    public void fillAllDirectly(double[] array, DensityFunction df) {
        this.arrayIndex = 0;
        
        // F8.4.D.1 DEEP DEBUG: measure fillAllDirectly breakdown
        long computeNs = 0;
        long loopOverheadNs = 0;
        int count = 0;

        long t0 = System.nanoTime();
        for (int i = this.cellHeight - 1; i >= 0; i--) {
            this.inCellY = i;

            for (int j = 0; j < this.cellWidth; j++) {
                this.inCellX = j;

                for (int k = 0; k < this.cellWidth; k++) {
                    this.inCellZ = k;
                    long tc0 = System.nanoTime();
                    array[this.arrayIndex++] = df.compute(this);
                    long tc1 = System.nanoTime();
                    computeNs += (tc1 - tc0);
                    count++;
                }
            }
        }
        long t1 = System.nanoTime();
        loopOverheadNs = (t1 - t0) - computeNs;
        
        // Accumulate for aggregate reporting
        fillAllDirectlyTotalNs += (t1 - t0);
        fillAllDirectlyComputeNs += computeNs;
        fillAllDirectlyOverheadNs += loopOverheadNs;
        fillAllDirectlyCount += count;
        fillAllDirectlyCalls++;
        
        // Log first 3 calls individually
        if (fillAllDirectlyLogged < 3) {
            System.out.println("[NoiseChunk] fillAllDirectly call#" + fillAllDirectlyLogged + 
                ": count=" + count + 
                " total=" + ((t1 - t0) / 1e6) + "ms" +
                " compute=" + (computeNs / 1e6) + "ms" +
                " overhead=" + (loopOverheadNs / 1e6) + "ms" +
                " df=" + df.getClass().getSimpleName());
            fillAllDirectlyLogged++;
        }
    }
    
    // F8.4.D.1 DEEP DEBUG: aggregate counters for fillAllDirectly
    public static long fillAllDirectlyTotalNs = 0;
    public static long fillAllDirectlyComputeNs = 0;
    public static long fillAllDirectlyOverheadNs = 0;
    public static long fillAllDirectlyCount = 0;
    public static long fillAllDirectlyCalls = 0;
    private static int fillAllDirectlyLogged = 0;

    /** MC {@code selectCellYZ} - pull the 8 cell corners and fill cell caches. */
    public void selectCellYZ(int cellY, int cellZ) {
        long t0 = System.nanoTime();
        this.interpolators.forEach(interpolator -> interpolator.selectCellYZ(cellY, cellZ));
        long t1 = System.nanoTime();
        this.fillingCell = true;
        this.cellStartBlockY = (cellY + this.cellNoiseMinY) * this.cellHeight;
        this.cellStartBlockZ = (this.firstCellZ + cellZ) * this.cellWidth;
        this.arrayInterpolationCounter++;

        // F8.4.D.1 DEEP DEBUG: count CacheAllInCell fills
        if (cellY == 0 && cellZ == 0 && cellCachesLogged == 0) {
            System.out.println("[NoiseChunk] cellCaches count: " + cellCaches.size());
            for (int i = 0; i < cellCaches.size(); i++) {
                CacheAllInCell cache = cellCaches.get(i);
                System.out.println("[NoiseChunk]   cache[" + i + "]: noiseFiller=" + 
                    cache.noiseFiller.getClass().getSimpleName());
            }
            cellCachesLogged++;
        }
        
        for (NoiseChunk.CacheAllInCell cache : this.cellCaches) {
            cache.noiseFiller.fillArray(cache.values, this);
        }
        long t2 = System.nanoTime();

        this.arrayInterpolationCounter++;
        this.fillingCell = false;
        
        // F8.4.D.1 DEEP DEBUG: accumulate timing
        selectCellInterpolatorNs += (t1 - t0);
        selectCellFillArrayNs += (t2 - t1);
    }
    
    // F8.4.D.1 DEEP DEBUG: timing accumulators for selectCellYZ breakdown
    public static long selectCellInterpolatorNs = 0;
    public static long selectCellFillArrayNs = 0;
    private static int cellCachesLogged = 0;

    /** MC {@code updateForY} - first interpolation pass (the 4 Y-edge lerps). */
    public void updateForY(int blockY, double delta) {
        this.inCellY = blockY - this.cellStartBlockY;
        this.interpolators.forEach(interpolator -> interpolator.updateForY(delta));
    }

    /** MC {@code updateForX} - second pass (the 2 X lerps on the Y plane). */
    public void updateForX(int blockX, double delta) {
        this.inCellX = blockX - this.cellStartBlockX;
        this.interpolators.forEach(interpolator -> interpolator.updateForX(delta));
    }

    /** MC {@code updateForZ} - final pass (the Z lerp). */
    public void updateForZ(int blockZ, double delta) {
        this.inCellZ = blockZ - this.cellStartBlockZ;
        this.interpolationCounter++;
        this.interpolators.forEach(interpolator -> interpolator.updateForZ(delta));
    }

    /** MC {@code stopInterpolation}. */
    public void stopInterpolation() {
        if (!this.interpolating) {
            throw new IllegalStateException("Staring interpolation twice");
        }
        this.interpolating = false;
    }

    /** MC {@code swapSlices} - slice0 <- slice1 for the next cell. */
    public void swapSlices() {
        this.interpolators.forEach(NoiseChunk.NoiseInterpolator::swapSlices);
    }

    /** MC {@code wrap} - memoized {@code wrapNew}; the entry point to wrap
     *  a router density function with the chunk's interpolators/caches. */
    public DensityFunction wrap(DensityFunction df) {
        return this.wrapped.computeIfAbsent(df, this::wrapNew);
    }

    private DensityFunction wrapNew(DensityFunction df) {
        if (df instanceof Marker marker) {
            return switch (marker.type()) {
                case Interpolated -> new NoiseChunk.NoiseInterpolator(marker.wrapped());
                case FlatCache -> new NoiseChunk.FlatCache(marker.wrapped(), true);
                case Cache2D -> new NoiseChunk.Cache2D(marker.wrapped());
                case CacheOnce -> new NoiseChunk.CacheOnce(marker.wrapped());
                case CacheAllInCell -> new NoiseChunk.CacheAllInCell(marker.wrapped());
            };
        } else {
            // MC also swaps BlendAlpha/BlendOffset for flat caches when the
            // blender is NOT empty - the engine is always empty (new worlds),
            // so the identity constants (1.0 / 0.0) are correct and kept.
            if (df == DensityFunctions.BeardifierMarker.INSTANCE) {
                return this.beardifier;
            } else {
                // MC's HolderHolder unwrap is bridge-side (no holders in the
                // pure motor) - plain DFs pass through.
                return df;
            }
        }
    }

    /** MC {@code NoiseChunk.Cache2D} - cache a value per (x,z) column. */
    static class Cache2D implements MarkerOrMarked, NoiseChunk.NoiseChunkDensityFunction {
        private final DensityFunction function;
        private long lastPos2D = ChunkPosUtil.INVALID_CHUNK_POS;
        private double lastValue;

        Cache2D(DensityFunction function) {
            this.function = function;
        }

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            int i = context.blockX();
            int j = context.blockZ();
            long k = ChunkPosUtil.asLong(i, j);
            if (this.lastPos2D == k) {
                return this.lastValue;
            }
            this.lastPos2D = k;
            double d0 = this.function.compute(context);
            this.lastValue = d0;
            return d0;
        }

        @Override
        public void fillArray(double[] array, DensityFunction.ContextProvider provider) {
            this.function.fillArray(array, provider);
        }

        @Override
        public DensityFunction wrapped() {
            return this.function;
        }

        @Override
        public Marker.Type type() {
            return Marker.Type.Cache2D;
        }
    }

    /** MC {@code NoiseChunk.CacheAllInCell} - precompute one whole cell. */
    class CacheAllInCell implements MarkerOrMarked, NoiseChunk.NoiseChunkDensityFunction {
        final DensityFunction noiseFiller;
        final double[] values;

        CacheAllInCell(DensityFunction noiseFiller) {
            this.noiseFiller = noiseFiller;
            this.values = new double[NoiseChunk.this.cellWidth * NoiseChunk.this.cellWidth * NoiseChunk.this.cellHeight];
            NoiseChunk.this.cellCaches.add(this);
        }

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            if (context != NoiseChunk.this) {
                return this.noiseFiller.compute(context);
            } else if (!NoiseChunk.this.interpolating) {
                throw new IllegalStateException("Trying to sample interpolator outside the interpolation loop");
            }
            int i = NoiseChunk.this.inCellX;
            int j = NoiseChunk.this.inCellY;
            int k = NoiseChunk.this.inCellZ;
            return i >= 0 && j >= 0 && k >= 0
                    && i < NoiseChunk.this.cellWidth
                    && j < NoiseChunk.this.cellHeight
                    && k < NoiseChunk.this.cellWidth
                ? this.values[((NoiseChunk.this.cellHeight - 1 - j) * NoiseChunk.this.cellWidth + i) * NoiseChunk.this.cellWidth + k]
                : this.noiseFiller.compute(context);
        }

        @Override
        public void fillArray(double[] array, DensityFunction.ContextProvider provider) {
            provider.fillAllDirectly(array, this);
        }

        @Override
        public DensityFunction wrapped() {
            return this.noiseFiller;
        }

        @Override
        public Marker.Type type() {
            return Marker.Type.CacheAllInCell;
        }
    }

    /** MC {@code NoiseChunk.CacheOnce} - cache per interpolation counter. */
    class CacheOnce implements MarkerOrMarked, NoiseChunk.NoiseChunkDensityFunction {
        private final DensityFunction function;
        private long lastCounter;
        private long lastArrayCounter;
        private double lastValue;
        private double[] lastArray;

        CacheOnce(DensityFunction function) {
            this.function = function;
        }

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            if (context != NoiseChunk.this) {
                return this.function.compute(context);
            } else if (this.lastArray != null && this.lastArrayCounter == NoiseChunk.this.arrayInterpolationCounter) {
                return this.lastArray[NoiseChunk.this.arrayIndex];
            } else if (this.lastCounter == NoiseChunk.this.interpolationCounter) {
                return this.lastValue;
            }
            this.lastCounter = NoiseChunk.this.interpolationCounter;
            double d0 = this.function.compute(context);
            this.lastValue = d0;
            return d0;
        }

        @Override
        public void fillArray(double[] array, DensityFunction.ContextProvider provider) {
            if (this.lastArray != null && this.lastArrayCounter == NoiseChunk.this.arrayInterpolationCounter) {
                System.arraycopy(this.lastArray, 0, array, 0, array.length);
            } else {
                this.wrapped().fillArray(array, provider);
                if (this.lastArray != null && this.lastArray.length == array.length) {
                    System.arraycopy(array, 0, this.lastArray, 0, array.length);
                } else {
                    this.lastArray = array.clone();
                }
                this.lastArrayCounter = NoiseChunk.this.arrayInterpolationCounter;
            }
        }

        @Override
        public DensityFunction wrapped() {
            return this.function;
        }

        @Override
        public Marker.Type type() {
            return Marker.Type.CacheOnce;
        }
    }

    /** MC {@code NoiseChunk.FlatCache} - a precomputed (x,z) table over the mesh. */
    class FlatCache implements MarkerOrMarked, NoiseChunk.NoiseChunkDensityFunction {
        private final DensityFunction noiseFiller;
        final double[][] values;

        FlatCache(DensityFunction noiseFiller, boolean fillNow) {
            this.noiseFiller = noiseFiller;
            this.values = new double[NoiseChunk.this.noiseSizeXZ + 1][NoiseChunk.this.noiseSizeXZ + 1];
            if (fillNow) {
                for (int i = 0; i <= NoiseChunk.this.noiseSizeXZ; i++) {
                    int j = NoiseChunk.this.firstNoiseX + i;
                    int k = QuartPos.toBlock(j);
                    for (int l = 0; l <= NoiseChunk.this.noiseSizeXZ; l++) {
                        int i1 = NoiseChunk.this.firstNoiseZ + l;
                        int j1 = QuartPos.toBlock(i1);
                        this.values[i][l] = noiseFiller.compute(new DensityFunction.SinglePointContext(k, 0, j1));
                    }
                }
            }
        }

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            int i = QuartPos.fromBlock(context.blockX());
            int j = QuartPos.fromBlock(context.blockZ());
            int k = i - NoiseChunk.this.firstNoiseX;
            int l = j - NoiseChunk.this.firstNoiseZ;
            int i1 = this.values.length;
            return k >= 0 && l >= 0 && k < i1 && l < i1 ? this.values[k][l] : this.noiseFiller.compute(context);
        }

        @Override
        public void fillArray(double[] array, DensityFunction.ContextProvider provider) {
            provider.fillAllDirectly(array, this);
        }

        @Override
        public DensityFunction wrapped() {
            return this.noiseFiller;
        }

        @Override
        public Marker.Type type() {
            return Marker.Type.FlatCache;
        }
    }

    /** Common contract of the chunk wrappers (min/max delegate to wrapped). */
    interface NoiseChunkDensityFunction extends DensityFunction {
        DensityFunction wrapped();

        @Override
        default double minValue() {
            return this.wrapped().minValue();
        }

        @Override
        default double maxValue() {
            return this.wrapped().maxValue();
        }
    }

    /**
     * MC {@code NoiseChunk.NoiseInterpolator} - the trilinear interpolator.
     * Holds two Y slices (one per adjacent cell in X); each slice is a
     * (Z x Y) table of mesh corners filled once per X cell.
     */
    public class NoiseInterpolator implements MarkerOrMarked, NoiseChunk.NoiseChunkDensityFunction {
        double[][] slice0;
        double[][] slice1;
        private final DensityFunction noiseFiller;
        // Package-private (not private) so the same-package tests can assert the
        // interpolation state; MC keeps these private.
        double noise000;
        double noise001;
        double noise100;
        double noise101;
        double noise010;
        double noise011;
        double noise110;
        double noise111;
        double valueXZ00;
        double valueXZ10;
        double valueXZ01;
        double valueXZ11;
        double valueZ0;
        double valueZ1;
        double value;

        NoiseInterpolator(DensityFunction noiseFiller) {
            this.noiseFiller = noiseFiller;
            this.slice0 = this.allocateSlice(NoiseChunk.this.cellCountY, NoiseChunk.this.cellCountXZ);
            this.slice1 = this.allocateSlice(NoiseChunk.this.cellCountY, NoiseChunk.this.cellCountXZ);
            NoiseChunk.this.interpolators.add(this);
        }

        private double[][] allocateSlice(int yCells, int xzCells) {
            int i = xzCells + 1;
            int j = yCells + 1;
            double[][] slice = new double[i][j];
            for (int k = 0; k < i; k++) {
                slice[k] = new double[j];
            }
            return slice;
        }

        void selectCellYZ(int cellY, int cellZ) {
            this.noise000 = this.slice0[cellZ][cellY];
            this.noise001 = this.slice0[cellZ + 1][cellY];
            this.noise100 = this.slice1[cellZ][cellY];
            this.noise101 = this.slice1[cellZ + 1][cellY];
            this.noise010 = this.slice0[cellZ][cellY + 1];
            this.noise011 = this.slice0[cellZ + 1][cellY + 1];
            this.noise110 = this.slice1[cellZ][cellY + 1];
            this.noise111 = this.slice1[cellZ + 1][cellY + 1];
        }

        void updateForY(double delta) {
            this.valueXZ00 = Mth.lerp(delta, this.noise000, this.noise010);
            this.valueXZ10 = Mth.lerp(delta, this.noise100, this.noise110);
            this.valueXZ01 = Mth.lerp(delta, this.noise001, this.noise011);
            this.valueXZ11 = Mth.lerp(delta, this.noise101, this.noise111);
        }

        void updateForX(double delta) {
            this.valueZ0 = Mth.lerp(delta, this.valueXZ00, this.valueXZ10);
            this.valueZ1 = Mth.lerp(delta, this.valueXZ01, this.valueXZ11);
        }

        void updateForZ(double delta) {
            this.value = Mth.lerp(delta, this.valueZ0, this.valueZ1);
        }

        @Override
        public double compute(DensityFunction.FunctionContext context) {
            if (context != NoiseChunk.this) {
                return this.noiseFiller.compute(context);
            } else if (!NoiseChunk.this.interpolating) {
                throw new IllegalStateException("Trying to sample interpolator outside the interpolation loop");
            } else {
                return NoiseChunk.this.fillingCell
                    ? Mth.lerp3(
                        (double) NoiseChunk.this.inCellX / (double) NoiseChunk.this.cellWidth,
                        (double) NoiseChunk.this.inCellY / (double) NoiseChunk.this.cellHeight,
                        (double) NoiseChunk.this.inCellZ / (double) NoiseChunk.this.cellWidth,
                        this.noise000,
                        this.noise100,
                        this.noise010,
                        this.noise110,
                        this.noise001,
                        this.noise101,
                        this.noise011,
                        this.noise111
                    )
                    : this.value;
            }
        }

        @Override
        public void fillArray(double[] array, DensityFunction.ContextProvider provider) {
            if (NoiseChunk.this.fillingCell) {
                provider.fillAllDirectly(array, this);
            } else {
                this.wrapped().fillArray(array, provider);
            }
        }

        @Override
        public DensityFunction wrapped() {
            return this.noiseFiller;
        }

        private void swapSlices() {
            double[][] tmp = this.slice0;
            this.slice0 = this.slice1;
            this.slice1 = tmp;
        }

        @Override
        public Marker.Type type() {
            return Marker.Type.Interpolated;
        }
    }
}
