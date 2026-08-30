// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.region;

import java.util.Objects;

/**
 * FASE 1.E — coordinates of a chunk mapped into its containing region.
 *
 * <p>A {@link #REGION_SIZE} x {@link #REGION_SIZE} grid of chunks forms one
 * region. Regions are addressed by their lower-left corner in chunk
 * coordinates, so chunks {@code (0,0)}, {@code (0,1)}, ..., {@code (7,7)}
 * all map to region {@code (0,0)}.</p>
 *
 * <p>Pure value object — no Minecraft dependency. Used by
 * {@link RegionPartitioner} and any caller that wants to group chunks by
 * spatial proximity for scheduling purposes (VERTIGO server-side, A/B
 * harness seed runs, multi-chunk GPU batches).</p>
 */
public final class RegionKey {

    /** Number of chunks per region side (8 -> 64 chunks per region). */
    public static final int REGION_SIZE = 8;

    /** Bit mask for fast modulo when chunk coords are non-negative. */
    public static final int REGION_MASK = REGION_SIZE - 1;

    private final int regionX;
    private final int regionZ;

    public RegionKey(int regionX, int regionZ) {
        this.regionX = regionX;
        this.regionZ = regionZ;
    }

    /**
     * Maps a chunk coordinate pair to its containing region. Handles negative
     * chunk coordinates correctly (Math.floorDiv / Math.floorMod).
     */
    public static RegionKey fromChunk(int chunkX, int chunkZ) {
        int rx = Math.floorDiv(chunkX, REGION_SIZE);
        int rz = Math.floorDiv(chunkZ, REGION_SIZE);
        return new RegionKey(rx, rz);
    }

    /** Lower-left chunk coordinate of this region (inclusive). */
    public int regionX() {
        return regionX;
    }

    public int regionZ() {
        return regionZ;
    }

    /** Lower-left chunk X (inclusive). */
    public int minChunkX() {
        return regionX * REGION_SIZE;
    }

    /** Lower-left chunk Z (inclusive). */
    public int minChunkZ() {
        return regionZ * REGION_SIZE;
    }

    /** Upper-right chunk X (exclusive). */
    public int maxChunkX() {
        return minChunkX() + REGION_SIZE;
    }

    public int maxChunkZ() {
        return minChunkZ() + REGION_SIZE;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof RegionKey)) return false;
        RegionKey that = (RegionKey) o;
        return regionX == that.regionX && regionZ == that.regionZ;
    }

    @Override
    public int hashCode() {
        return Objects.hash(regionX, regionZ);
    }

    @Override
    public String toString() {
        return "RegionKey{" + regionX + "," + regionZ + "}";
    }
}