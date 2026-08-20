package team.visceral.organellium.engine.aquifer;

import java.util.Arrays;
import team.visceral.organellium.engine.func.DensityFunction;
import team.visceral.organellium.engine.func.DimensionConstants;
import team.visceral.organellium.engine.func.Mth;
import team.visceral.organellium.engine.noise.BlockPosUtil;
import team.visceral.organellium.engine.noise.NoiseChunk;
import team.visceral.organellium.engine.random.PositionalRandomFactory;
import team.visceral.organellium.engine.random.RandomSource;
import team.visceral.organellium.engine.router.NoiseRouter;

/**
 * Port of MC's {@code Aquifer.NoiseBasedAquifer} (1.21.1) — the 3-center
 * pressure field that decides where water/lava fills the terrain.
 *
 * <p>INNOVACIÓN F8.1-bis: fluidos como {@link FluidKind} (no BlockState),
 * {@code MutableDouble} → array local, {@code SectionPos} → aritmética de
 * bloques, {@code DimensionType.WAY_BELOW_MIN_Y} → {@link DimensionConstants}.
 * El algoritmo es bit-exacto contra el bytecode verificado 2026-08-13.</p>
 */
// [DELTA] — F8.1-bis: acuífero ruidoso del motor funcional.
public class NoiseBasedAquifer implements Aquifer {

    private static final int X_RANGE = 10;
    private static final int Y_RANGE = 9;
    private static final int Z_RANGE = 10;
    private static final int X_SEPARATION = 6;
    private static final int Y_SEPARATION = 3;
    private static final int Z_SEPARATION = 6;
    private static final int X_SPACING = 16;
    private static final int Y_SPACING = 12;
    private static final int Z_SPACING = 16;
    private static final int MAX_REASONABLE_DISTANCE_TO_AQUIFER_CENTER = 11;
    private static final double FLOWING_UPDATE_SIMULARITY = similarity(Mth.square(10), Mth.square(12));

    private final NoiseChunk noiseChunk;
    private final DensityFunction barrierNoise;
    private final DensityFunction fluidLevelFloodednessNoise;
    private final DensityFunction fluidLevelSpreadNoise;
    private final DensityFunction lavaNoise;
    private final PositionalRandomFactory positionalRandomFactory;
    private final FluidStatus[] aquiferCache;
    private final long[] aquiferLocationCache;
    private final FluidPicker globalFluidPicker;
    private final DensityFunction erosion;
    private final DensityFunction depth;
    private boolean shouldScheduleFluidUpdate;
    /** F8.4.C: reusable barrier cache (was double[] allocated per computeSubstance call — 98K allocs/chunk). */
    private double barrierCacheValue;
    private boolean barrierCacheValid;
    /** F8.4.C: reusable SinglePointContext for aquifer DF evaluations (avoids alloc per block). */
    private final DensityFunction.MutableFunctionContext tempContext =
        new DensityFunction.MutableFunctionContext(0, 0, 0);
    private final int minGridX;
    private final int minGridY;
    private final int minGridZ;
    private final int gridSizeX;
    private final int gridSizeZ;

    private static final int[][] SURFACE_SAMPLING_OFFSETS_IN_CHUNKS = new int[][] {
        {0, 0}, {-2, -1}, {-1, -1}, {0, -1}, {1, -1}, {-3, 0}, {-2, 0}, {-1, 0}, {1, 0}, {-2, 1}, {-1, 1}, {0, 1}, {1, 1}
    };

    NoiseBasedAquifer(
        NoiseChunk noiseChunk,
        int chunkMinBlockX,
        int chunkMinBlockZ,
        NoiseRouter router,
        PositionalRandomFactory randomFactory,
        int minY,
        int height,
        FluidPicker globalFluidPicker
    ) {
        this.noiseChunk = noiseChunk;
        this.barrierNoise = router.barrierNoise();
        this.fluidLevelFloodednessNoise = router.fluidLevelFloodednessNoise();
        this.fluidLevelSpreadNoise = router.fluidLevelSpreadNoise();
        this.lavaNoise = router.lavaNoise();
        this.erosion = router.erosion();
        this.depth = router.depth();
        this.positionalRandomFactory = randomFactory;
        int maxBlockX = chunkMinBlockX + 15;
        int maxBlockZ = chunkMinBlockZ + 15;
        this.minGridX = this.gridX(chunkMinBlockX) - 1;
        this.globalFluidPicker = globalFluidPicker;
        int i = this.gridX(maxBlockX) + 1;
        this.gridSizeX = i - this.minGridX + 1;
        this.minGridY = this.gridY(minY) - 1;
        int j = this.gridY(minY + height) + 1;
        int gridSizeY = j - this.minGridY + 1;
        this.minGridZ = this.gridZ(chunkMinBlockZ) - 1;
        int l = this.gridZ(maxBlockZ) + 1;
        this.gridSizeZ = l - this.minGridZ + 1;
        int size = this.gridSizeX * gridSizeY * this.gridSizeZ;
        this.aquiferCache = new FluidStatus[size];
        this.aquiferLocationCache = new long[size];
        Arrays.fill(this.aquiferLocationCache, Long.MAX_VALUE);
    }

    private int getIndex(int gridX, int gridY, int gridZ) {
        int i = gridX - this.minGridX;
        int j = gridY - this.minGridY;
        int k = gridZ - this.minGridZ;
        return (j * this.gridSizeZ + k) * this.gridSizeX + i;
    }

    @Override
    public FluidKind computeSubstance(DensityFunction.FunctionContext context, double density) {
        int x = context.blockX();
        int y = context.blockY();
        int z = context.blockZ();
        if (density > 0.0) {
            this.shouldScheduleFluidUpdate = false;
            return null;
        } else {
            FluidStatus global = this.globalFluidPicker.computeFluid(x, y, z);
            if (global.at(y).isLava()) {
                this.shouldScheduleFluidUpdate = false;
                return FluidKind.LAVA;
            } else {
                int l = Math.floorDiv(x - 5, 16);
                int i1 = Math.floorDiv(y + 1, 12);
                int j1 = Math.floorDiv(z - 5, 16);
                int k1 = Integer.MAX_VALUE;
                int l1 = Integer.MAX_VALUE;
                int i2 = Integer.MAX_VALUE;
                long j2 = 0L;
                long k2 = 0L;
                long l2 = 0L;

                for (int i3 = 0; i3 <= 1; i3++) {
                    for (int j3 = -1; j3 <= 1; j3++) {
                        for (int k3 = 0; k3 <= 1; k3++) {
                            int l3 = l + i3;
                            int i4 = i1 + j3;
                            int j4 = j1 + k3;
                            int k4 = this.getIndex(l3, i4, j4);
                            long i5 = this.aquiferLocationCache[k4];
                            long l4;
                            if (i5 != Long.MAX_VALUE) {
                                l4 = i5;
                            } else {
                                RandomSource randomsource = this.positionalRandomFactory.at(l3, i4, j4);
                                l4 = BlockPosUtil.asLong(
                                    l3 * 16 + randomsource.nextInt(X_RANGE),
                                    i4 * Y_SPACING + randomsource.nextInt(Y_RANGE),
                                    j4 * 16 + randomsource.nextInt(Z_RANGE)
                                );
                                this.aquiferLocationCache[k4] = l4;
                            }

                            int i6 = BlockPosUtil.getX(l4) - x;
                            int j5 = BlockPosUtil.getY(l4) - y;
                            int k5 = BlockPosUtil.getZ(l4) - z;
                            int l5 = i6 * i6 + j5 * j5 + k5 * k5;
                            if (k1 >= l5) {
                                l2 = k2;
                                k2 = j2;
                                j2 = l4;
                                i2 = l1;
                                l1 = k1;
                                k1 = l5;
                            } else if (l1 >= l5) {
                                l2 = k2;
                                k2 = l4;
                                i2 = l1;
                                l1 = l5;
                            } else if (i2 >= l5) {
                                l2 = l4;
                                i2 = l5;
                            }
                        }
                    }
                }

                FluidStatus status1 = this.getAquiferStatus(j2);
                double d1 = similarity(k1, l1);
                FluidKind fluid = status1.at(y);
                if (d1 <= 0.0) {
                    this.shouldScheduleFluidUpdate = d1 >= FLOWING_UPDATE_SIMULARITY;
                    return fluid;
                } else if (fluid.isWater() && this.globalFluidPicker.computeFluid(x, y - 1, z).at(y - 1).isLava()) {
                    this.shouldScheduleFluidUpdate = true;
                    return fluid;
                } else {
                    // F8.4.C: reset barrier cache per block (reuses field instead of double[] alloc)
                    barrierCacheValid = false;
                    FluidStatus status2 = this.getAquiferStatus(k2);
                    double d2 = d1 * this.calculatePressure(context, status2, status1);
                    if (density + d2 > 0.0) {
                        this.shouldScheduleFluidUpdate = false;
                        return null;
                    } else {
                        FluidStatus status3 = this.getAquiferStatus(l2);
                        double d0 = similarity(k1, i2);
                        if (d0 > 0.0) {
                            double d3 = d1 * d0 * this.calculatePressure(context, status3, status1);
                            if (density + d3 > 0.0) {
                                this.shouldScheduleFluidUpdate = false;
                                return null;
                            }
                        }

                        double d4 = similarity(l1, i2);
                        if (d4 > 0.0) {
                            double d5 = d1 * d4 * this.calculatePressure(context, status3, status2);
                            if (density + d5 > 0.0) {
                                this.shouldScheduleFluidUpdate = false;
                                return null;
                            }
                        }

                        this.shouldScheduleFluidUpdate = true;
                        return fluid;
                    }
                }
            }
        }
    }

    @Override
    public boolean shouldScheduleFluidUpdate() {
        return this.shouldScheduleFluidUpdate;
    }

    private static double similarity(int a, int b) {
        return 1.0 - (double) Math.abs(b - a) / 25.0;
    }

    private double calculatePressure(
        DensityFunction.FunctionContext context, FluidStatus statusA, FluidStatus statusB
    ) {
        int y = context.blockY();
        FluidKind fluidA = statusA.at(y);
        FluidKind fluidB = statusB.at(y);
        if ((!fluidA.isLava() || !fluidB.isWater()) && (!fluidA.isWater() || !fluidB.isLava())) {
            int j = Math.abs(statusA.fluidLevel() - statusB.fluidLevel());
            if (j == 0) {
                return 0.0;
            } else {
                double d0 = 0.5 * (double) (statusA.fluidLevel() + statusB.fluidLevel());
                double d1 = (double) y + 0.5 - d0;
                double d2 = (double) j / 2.0;
                double d3 = 0.0;
                double d4 = 2.5;
                double d5 = 1.5;
                double d6 = 3.0;
                double d7 = 10.0;
                double d8 = 3.0;
                double d9 = d2 - Math.abs(d1);
                double d10;
                if (d1 > 0.0) {
                    double d11 = 0.0 + d9;
                    d10 = d11 > 0.0 ? d11 / 1.5 : d11 / 2.5;
                } else {
                    double d15 = 3.0 + d9;
                    d10 = d15 > 0.0 ? d15 / 3.0 : d15 / 10.0;
                }

                double d12;
                if (d10 >= -2.0 && d10 <= 2.0) {
                    // F8.4.C: use field barrier cache instead of double[] alloc
                    if (!barrierCacheValid) {
                        double d14 = this.barrierNoise.compute(context);
                        barrierCacheValue = d14;
                        barrierCacheValid = true;
                        d12 = d14;
                    } else {
                        d12 = barrierCacheValue;
                    }
                } else {
                    d12 = 0.0;
                }

                return 2.0 * (d12 + d10);
            }
        } else {
            return 2.0;
        }
    }

    private int gridX(int x) {
        return Math.floorDiv(x, 16);
    }

    private int gridY(int y) {
        return Math.floorDiv(y, 12);
    }

    private int gridZ(int z) {
        return Math.floorDiv(z, 16);
    }

    private FluidStatus getAquiferStatus(long packedPos) {
        int i = BlockPosUtil.getX(packedPos);
        int j = BlockPosUtil.getY(packedPos);
        int k = BlockPosUtil.getZ(packedPos);
        int l = this.gridX(i);
        int i1 = this.gridY(j);
        int j1 = this.gridZ(k);
        int k1 = this.getIndex(l, i1, j1);
        FluidStatus status = this.aquiferCache[k1];
        if (status != null) {
            return status;
        } else {
            FluidStatus computed = this.computeFluid(i, j, k);
            this.aquiferCache[k1] = computed;
            return computed;
        }
    }

    private FluidStatus computeFluid(int x, int y, int z) {
        FluidStatus global = this.globalFluidPicker.computeFluid(x, y, z);
        int i = Integer.MAX_VALUE;
        int j = y + 12;
        int k = y - 12;
        boolean flag = false;

        for (int[] offset : SURFACE_SAMPLING_OFFSETS_IN_CHUNKS) {
            int l = x + offset[0] * 16;
            int i1 = z + offset[1] * 16;
            int j1 = this.noiseChunk.preliminarySurfaceLevel(l, i1);
            int k1 = j1 + 8;
            boolean flag1 = offset[0] == 0 && offset[1] == 0;
            if (flag1 && k > k1) {
                return global;
            }

            boolean flag2 = j > k1;
            if (flag2 || flag1) {
                FluidStatus surfaceStatus = this.globalFluidPicker.computeFluid(l, k1, i1);
                if (!surfaceStatus.at(k1).isAir()) {
                    if (flag1) {
                        flag = true;
                    }

                    if (flag2) {
                        return surfaceStatus;
                    }
                }
            }

            i = Math.min(i, j1);
        }

        int l1 = this.computeSurfaceLevel(x, y, z, global, i, flag);
        return new FluidStatus(l1, this.computeFluidType(x, y, z, global, l1));
    }

    private int computeSurfaceLevel(int x, int y, int z, FluidStatus global, int minSurfaceLevel, boolean flag) {
        // F8.4.C: reuse tempContext instead of allocating SinglePointContext per call
        tempContext.setX(x); tempContext.setY(y); tempContext.setZ(z);
        double d0;
        double d1;
        if (Aquifer.isDeepDarkRegion(this.erosion, this.depth, tempContext)) {
            d0 = -1.0;
            d1 = -1.0;
        } else {
            int i = minSurfaceLevel + 8 - y;
            double d2 = flag ? Mth.clampedMap(i, 0.0, 64.0, 1.0, 0.0) : 0.0;
            double d3 = Mth.clamp(this.fluidLevelFloodednessNoise.compute(tempContext), -1.0, 1.0);
            double d4 = Mth.map(d2, 1.0, 0.0, -0.3, 0.8);
            double d5 = Mth.map(d2, 1.0, 0.0, -0.8, 0.4);
            d0 = d3 - d5;
            d1 = d3 - d4;
        }

        int k;
        if (d1 > 0.0) {
            k = global.fluidLevel();
        } else if (d0 > 0.0) {
            k = this.computeRandomizedFluidSurfaceLevel(x, y, z, minSurfaceLevel);
        } else {
            k = DimensionConstants.WAY_BELOW_MIN_Y;
        }

        return k;
    }

    private int computeRandomizedFluidSurfaceLevel(int x, int y, int z, int minSurfaceLevel) {
        int k = Math.floorDiv(x, 16);
        int l = Math.floorDiv(y, 40);
        int i1 = Math.floorDiv(z, 16);
        int j1 = l * 40 + 20;
        tempContext.setXYZ(k, l, i1);
        double d0 = this.fluidLevelSpreadNoise.compute(tempContext) * 10.0;
        int l1 = Mth.quantize(d0, 3);
        int i2 = j1 + l1;
        return Math.min(minSurfaceLevel, i2);
    }

    private FluidKind computeFluidType(int x, int y, int z, FluidStatus global, int fluidSurfaceLevel) {
        FluidKind fluidType = global.fluidType();
        if (fluidSurfaceLevel <= -10
            && fluidSurfaceLevel != DimensionConstants.WAY_BELOW_MIN_Y
            && !global.fluidType().isLava()) {
            int k = Math.floorDiv(x, 64);
            int l = Math.floorDiv(y, 40);
            int i1 = Math.floorDiv(z, 64);
            tempContext.setXYZ(k, l, i1);
            double d0 = this.lavaNoise.compute(tempContext);
            if (Math.abs(d0) > 0.3) {
                fluidType = FluidKind.LAVA;
            }
        }

        return fluidType;
    }
}
