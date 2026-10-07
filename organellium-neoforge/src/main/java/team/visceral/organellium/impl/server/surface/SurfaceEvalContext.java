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
     * Equivale a {@code SurfaceRules.Context.updateY()}.
     */
    public void updateY(int x, int y, int z, int stoneDepthAbove, int stoneDepthBelow, int waterHeight) {
        this.blockX = x;
        this.blockY = y;
        this.blockZ = z;
        this.stoneDepthAbove = stoneDepthAbove;
        this.stoneDepthBelow = stoneDepthBelow;
        this.waterHeight = waterHeight;
        // El bioma se actualiza solo cuando cambia la columna
        // (el interprete lo maneja)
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

    private int computeMinSurfaceLevel(int x, int z) {
        // Implementacion simplificada: usa el nivel de superficie preliminar
        // de la celda actual. La implementacion real necesita interpolar
        // entre las 4 celdas vecinas como hace vanilla.
        int cellX = x >> 4;
        int cellZ = z >> 4;
        int prelim = getPreliminarySurfaceLevel(cellX, cellZ);
        return prelim + surfaceDepth - 8;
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
        if (anchor instanceof net.minecraft.world.level.levelgen.VerticalAnchor.Absolute a) {
            return a.y();
        }
        if (anchor instanceof net.minecraft.world.level.levelgen.VerticalAnchor.AboveBottom b) {
            return minGenY + b.offset();
        }
        if (anchor instanceof net.minecraft.world.level.levelgen.VerticalAnchor.BelowTop t) {
            return genDepth - 1 + minGenY - t.offset();
        }
        throw new UnsupportedOperationException(
                "I1: VerticalAnchor desconocido " + anchor.getClass().getName());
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
