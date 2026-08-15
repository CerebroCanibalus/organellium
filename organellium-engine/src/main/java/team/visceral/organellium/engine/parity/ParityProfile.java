package team.visceral.organellium.engine.parity;

import java.util.Objects;

/**
 * A worldgen parity check profile for one dimension (F8.3b).
 *
 * <p>Pure engine data (no Minecraft): identifies a dimension by its registry
 * key string (e.g. {@code minecraft:overworld}, {@code modid:dimension}), the
 * seed to sample with, which chunk to check, and the sampling resolution.
 * The NeoForge bridge ({@code ParityDimensionBridge}) resolves the key to real
 * worldgen settings and runs the parity comparison against vanilla.</p>
 *
 * @param dimensionKey dimension registry key ({@code namespace:path})
 * @param seed         world seed used for both sides of the comparison
 * @param chunkX       chunk X to sample (worldgen parity is chunk-local)
 * @param chunkZ       chunk Z to sample
 * @param stepY        vertical sampling step in blocks (must divide the height)
 */
// [DELTA] — F8.3b: perfil de paridad de dimensión (motor puro).
public record ParityProfile(
        String dimensionKey,
        long seed,
        int chunkX,
        int chunkZ,
        int stepY
) {

    /** Compact constructor: validates invariants that would break a parity run. */
    public ParityProfile {
        Objects.requireNonNull(dimensionKey, "dimensionKey");
        if (dimensionKey.isEmpty()) {
            throw new IllegalArgumentException("dimensionKey cannot be empty");
        }
        if (stepY <= 0) {
            throw new IllegalArgumentException("stepY must be > 0");
        }
    }

    /** Short human-readable id: {@code namespace:path (seed, chunk x,z, stepY)}. */
    public String describe() {
        return dimensionKey + " (seed=" + seed + ", chunk=" + chunkX + "," + chunkZ + ", stepY=" + stepY + ")";
    }
}
