// [DELTA] Organellium (2026-08-28) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.region;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * FASE 1.E — groups chunks into regions for batch scheduling.
 *
 * <p>Replaces ad-hoc per-chunk scheduling with per-region scheduling:
 * the engine drains one region at a time, so all chunks in a region can
 * share GPU/CPU batch dispatches, cache lines, and memory pools.</p>
 *
 * <p>Pure data structure — no Minecraft types. The caller passes
 * arbitrary {@link ChunkKey} objects and gets back a map keyed by
 * {@link RegionKey} with the input chunks grouped accordingly.</p>
 *
 * <p>Two access modes:</p>
 * <ul>
 *   <li>{@link #partitionByRegion(Collection)} — HashMap, O(n) grouping,
 *       no ordering guarantee. Good for one-shot partition before a
 *       batch dispatch.</li>
 *   <li>{@link #partitionByRegionOrdered(Collection)} — TreeMap, O(n log n)
 *       with regions sorted by ascending {@code (regionX, regionZ)}.
 *       Good when the caller wants to drain regions in a deterministic
 *       order (A/B harness reproducibility).</li>
 * </ul>
 */
public final class RegionPartitioner {

    /** Adapter — the caller provides X/Z coords for each chunk key. */
    public interface ChunkKey {
        int chunkX();
        int chunkZ();
    }

    private RegionPartitioner() {
    }

    /**
     * Group chunks by region. Returns an unordered map suitable for batch
     * dispatch where region order does not matter (the scheduler may
     * dispatch them all in parallel).
     */
    public static <T extends ChunkKey> Map<RegionKey, List<T>> partitionByRegion(Collection<T> chunks) {
        Map<RegionKey, List<T>> result = new HashMap<>();
        for (T chunk : chunks) {
            result.computeIfAbsent(
                    RegionKey.fromChunk(chunk.chunkX(), chunk.chunkZ()),
                    k -> new ArrayList<>()).add(chunk);
        }
        return result;
    }

    /**
     * Group chunks by region with deterministic region order (ascending
     * by {@code (regionX, regionZ)}). Use this when the A/B harness or
     * telemetry needs reproducible region traversal.
     */
    public static <T extends ChunkKey> Map<RegionKey, List<T>> partitionByRegionOrdered(Collection<T> chunks) {
        Map<RegionKey, List<T>> result = new TreeMap<>((a, b) -> {
            int d = Integer.compare(a.regionX(), b.regionX());
            return d != 0 ? d : Integer.compare(a.regionZ(), b.regionZ());
        });
        for (T chunk : chunks) {
            result.computeIfAbsent(
                    RegionKey.fromChunk(chunk.chunkX(), chunk.chunkZ()),
                    k -> new ArrayList<>()).add(chunk);
        }
        return result;
    }

    /**
     * Count chunks per region. Useful for telemetry: "region (0,0) has 64
     * chunks, region (1,0) has 47" — when batch dispatch sees an
     * unbalanced region, it can re-route the stragglers.
     */
    public static <T extends ChunkKey> Map<RegionKey, Integer> countByRegion(Collection<T> chunks) {
        Map<RegionKey, Integer> result = new HashMap<>();
        for (T chunk : chunks) {
            result.merge(
                    RegionKey.fromChunk(chunk.chunkX(), chunk.chunkZ()),
                    1, Integer::sum);
        }
        return result;
    }
}