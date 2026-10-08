// [DELTA]
package team.visceral.organellium.impl.server.surface;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import team.visceral.organellium.impl.worldgen.VanillaBlockStateRef;

/**
 * Contexto de evaluacion de reglas de superficie sin allocaciones.
 *
 * <p>Contiene toda la informacion que las condiciones necesitan (bioma, ruido, Y,
 * agua, piedra, etc.) en campos planos. El interprete actualiza estos campos
 * directamente en vez de crear objetos temporales.
 *
 * <p>Ver ADR 0007 para el diseno completo.
 */
public final class SurfaceEvalContext {

    // Posicion actual
    public int blockX;
    public int blockY;
    public int blockZ;

    // Bioma actual (cacheado por updateY)
    public Holder<Biome> biome;

    // Profundidad de piedra (cacheada por updateY)
    public int stoneDepthBelow;
    public int stoneDepthAbove;

    // Altura de agua (cacheada por updateY)
    public int waterHeight;

    // Profundidad de superficie (cacheada por updateXZ)
    public int surfaceDepth;

    // Nivel de superficie minimo (cacheado por updateXZ)
    public int minSurfaceLevel;

    // Ruido de superficie secundario (cacheado por updateXZ)
    public double surfaceSecondary;

    // Referencias al sistema de superficie (para condiciones complejas)
    public final SurfaceSystemRef systemRef;
    private final RandomState randomState;
    private final NoiseChunk noiseChunk;

    // ------------------------------------------------------------------
    // I1 perf (2026-10-07): memo LazyXZ por columna (vanilla: NoiseThreshold
    // y Steep = LazyXZ -> 1 evaluacion POR COLUMNA; sin esto NOISE corre
    // noise.getValue() y STEEP 4 heightmaps POR BLOQUE). Invalidado por la
    // COLUMNA OBSERVADA (blockX/blockZ), no por updateXZ: robusto aunque el
    // caller pinee campos a mano (bench). 8 slots directos por poolIdx.
    // ------------------------------------------------------------------
    private int memoColX = Integer.MIN_VALUE;
    private int memoColZ = Integer.MIN_VALUE;
    private final long[] xzKeys = new long[8];
    private final boolean[] xzVals = new boolean[8];
    private final boolean[] xzValid = new boolean[8];

    /** -1 = miss; 0/1 = valor memoizado de (condId,poolIdx) en esta columna. */
    public int xzMemoGet(int condId, int poolIdx) {
        syncMemoColumn();
        int i = poolIdx & 7;
        long key = ((long) condId << 32) | (poolIdx & 0xFFFFFFFFL);
        if (xzValid[i] && xzKeys[i] == key) {
            return xzVals[i] ? 1 : 0;
        }
        return -1;
    }

    public void xzMemoPut(int condId, int poolIdx, boolean value) {
        syncMemoColumn();
        int i = poolIdx & 7;
        xzKeys[i] = ((long) condId << 32) | (poolIdx & 0xFFFFFFFFL);
        xzVals[i] = value;
        xzValid[i] = true;
    }

    private void syncMemoColumn() {
        if (memoColX != blockX || memoColZ != blockZ) {
            memoColX = blockX;
            memoColZ = blockZ;
            java.util.Arrays.fill(xzValid, false);
        }
    }

    // ------------------------------------------------------------------
    // I1 perf: memos de VGRAD (factory posicional) y anclas - vanilla las
    // resuelve UNA vez por apply(); nosotros por eval sin memo (map lookup
    // por posicion). Aqui se resuelven una vez por frame/contexto.
    // ------------------------------------------------------------------
    private final java.util.Map<net.minecraft.resources.ResourceLocation,
            net.minecraft.world.level.levelgen.PositionalRandomFactory> factoryMemo =
            new java.util.HashMap<>();

    private final java.util.Map<net.minecraft.world.level.levelgen.VerticalAnchor, Integer> anchorMemo =
            new java.util.IdentityHashMap<>();

    public SurfaceEvalContext(
        SurfaceSystemRef systemRef,
        RandomState randomState,
        NoiseChunk noiseChunk
    ) {
        this.systemRef = systemRef;
        this.randomState = randomState;
        this.noiseChunk = noiseChunk;
    }

    /**
     * Actualiza el contexto para una nueva columna (X, Z).
     * Equivale a {@code SurfaceRules.Context.updateXZ()}.
     */
    public void updateXZ(int x, int z) {
        this.blockX = x;
        this.blockZ = z;
        this.surfaceDepth = systemRef.getSurfaceDepth(x, z);
        this.surfaceSecondary = systemRef.getSurfaceSecondary(x, z);
        this.minSurfaceLevel = computeMinSurfaceLevel(x, z);
    }

    /**
     * Actualiza el contexto para un nuevo bloque (X, Y, Z).
     * Equivale a {@code SurfaceRules.Context.updateY()} - EXACTO: vanilla
     * re-memoiza el bioma POR BLOQUE (Suppliers.memoize en updateY), asi que
     * este mirror DEBE invalidar el cache del bioma si no (bug R2 2026-10-07:
     * biomas 3D servidos stale desde la primera columna).
     */
    public void updateY(int x, int y, int z, int stoneDepthAbove, int stoneDepthBelow, int waterHeight) {
        this.blockX = x;
        this.blockY = y;
        this.blockZ = z;
        this.stoneDepthAbove = stoneDepthAbove;
        this.stoneDepthBelow = stoneDepthBelow;
        this.waterHeight = waterHeight;
        this.biome = null; // vanilla: nueva memoizacion por posicion
    }

    /**
     * Obtiene el bioma actual. Si no esta cacheado, lo calcula.
     */
    public Holder<Biome> getBiome() {
        if (this.biome == null) {
            this.biome = systemRef.getBiome(blockX, blockY, blockZ);
        }
        return this.biome;
    }

    /**
     * Obtiene el valor de ruido para una posicion dada.
     */
    public double getNoise(ResourceKey<NormalNoise.NoiseParameters> params, double x, double y, double z) {
        NormalNoise noise = randomState.getOrCreateNoise(params);
        return noise.getValue(x, y, z);
    }

    /**
     * Obtiene el nivel de superficie preliminar para una celda de 16x16.
     */
    public int getPreliminarySurfaceLevel(int cellX, int cellZ) {
        return noiseChunk.preliminarySurfaceLevel(cellX << 4, cellZ << 4);
    }

    /**
     * Obtiene la altura del heightmap para una posicion dada.
     */
    public int getHeight(int x, int z) {
        return systemRef.getHeight(x, z);
    }

    /**
     * Verifica si un bloque es piedra (no aire, no fluido).
     */
    public boolean isStone(BlockState state) {
        return new VanillaBlockStateRef(state).isStone();
    }

    /**
     * Obtiene el estado de bloque por defecto del sistema.
     */
    public BlockState getDefaultBlock() {
        return systemRef.getDefaultBlock();
    }

    /**
     * Obtiene el nivel del mar.
     */
    public int getSeaLevel() {
        return systemRef.getSeaLevel();
    }

    private long prelimCellOrigin = Long.MIN_VALUE;
    private final int[] prelimCache = new int[4];

    private int computeMinSurfaceLevel(int x, int z) {
        // EXACTO vs Context.getMinSurfaceLevel (extract 2026-10-07): lerp2
        // bilineal de las 4 celdas vecinas (cell = >>4) + surfaceDepth - 8.
        // Cache por CELDA (como vanilla: lastPreliminarySurfaceCellOrigin):
        // 4 computeIfAbsent de mapa por CHUNK en vez de 4 por columna.
        int cellX = x >> 4;
        int cellZ = z >> 4;
        long origin = ((long) cellX << 32) | (cellZ & 0xFFFFFFFFL);
        if (origin != prelimCellOrigin) {
            prelimCellOrigin = origin;
            prelimCache[0] = getPreliminarySurfaceLevel(cellX << 4, cellZ << 4);
            prelimCache[1] = getPreliminarySurfaceLevel((cellX + 1) << 4, cellZ << 4);
            prelimCache[2] = getPreliminarySurfaceLevel(cellX << 4, (cellZ + 1) << 4);
            prelimCache[3] = getPreliminarySurfaceLevel((cellX + 1) << 4, (cellZ + 1) << 4);
        }
        float fx = (x & 15) / 16.0F;
        float fz = (z & 15) / 16.0F;
        int l = net.minecraft.util.Mth.floor(net.minecraft.util.Mth.lerp2(fx, fz,
                (double) prelimCache[0], (double) prelimCache[1],
                (double) prelimCache[2], (double) prelimCache[3]));
        return l + surfaceDepth - 8;
    }

    // ------------------------------------------------------------------
    // I1 R1.b - helpers de condiciones (espejo de los computes del extract,
    // con datos del contexto: cero allocs en el hot path).
    // ------------------------------------------------------------------

    /** VGRAD: random posicional por nombre (memo por frame; vanilla: 1x por apply). */
    public float getGradientFloat(net.minecraft.resources.ResourceLocation name, int x, int y, int z) {
        net.minecraft.world.level.levelgen.PositionalRandomFactory factory = factoryMemo.get(name);
        if (factory == null) {
            factory = randomState.getOrCreateRandomFactory(name);
            factoryMemo.put(name, factory);
        }
        return factory.at(x, y, z).nextFloat();
    }

    /** Reusable: TEMP llama biome.coldEnoughToSnow(pos) - MutableBlockPos propio. */
    private final net.minecraft.core.BlockPos.MutableBlockPos tempPos =
            new net.minecraft.core.BlockPos.MutableBlockPos();

    /** TEMP: Context.TemperatureHelperCondition.compute (exacto). */
    public boolean coldEnoughToSnow(int x, int y, int z) {
        return getBiome().value().coldEnoughToSnow(tempPos.set(x, y, z));
    }

    // ------------------------------------------------------------------
    // I1 (ADR 0007) - resolucion de VerticalAnchor para OP_YCHECK.
    // Espejo EXACTO de VerticalAnchor.resolveY(WorldGenerationContext):
    //   Absolute -> y | AboveBottom -> minGenY + offset
    //   BelowTop -> genDepth - 1 + minGenY - offset
    // R2 setea minGenY/genDepth del mundo real; tests/bench los setean solos.
    // ------------------------------------------------------------------

    /** Y minimo de generacion del mundo (R2: WorldGenerationContext.getMinGenY). */
    public int minGenY = -64;
    /** Profundidad de generacion (R2: WorldGenerationContext.getGenDepth). */
    public int genDepth = 384;

    public int resolveAnchorY(net.minecraft.world.level.levelgen.VerticalAnchor anchor) {
        Integer cached = anchorMemo.get(anchor);
        if (cached != null) {
            return cached;
        }
        int resolved;
        if (anchor instanceof net.minecraft.world.level.levelgen.VerticalAnchor.Absolute a) {
            resolved = a.y();
        } else if (anchor instanceof net.minecraft.world.level.levelgen.VerticalAnchor.AboveBottom b) {
            resolved = minGenY + b.offset();
        } else if (anchor instanceof net.minecraft.world.level.levelgen.VerticalAnchor.BelowTop t) {
            resolved = genDepth - 1 + minGenY - t.offset();
        } else {
            throw new UnsupportedOperationException(
                    "I1: VerticalAnchor desconocido " + anchor.getClass().getName());
        }
        anchorMemo.put(anchor, resolved);
        return resolved;
    }

    /**
     * Referencia opaca al SurfaceSystem para evitar dependencias circulares.
     */
    public interface SurfaceSystemRef {
        int getSurfaceDepth(int x, int z);
        double getSurfaceSecondary(int x, int z);
        Holder<Biome> getBiome(int x, int y, int z);
        int getHeight(int x, int z);
        BlockState getDefaultBlock();
        int getSeaLevel();
    }
}
