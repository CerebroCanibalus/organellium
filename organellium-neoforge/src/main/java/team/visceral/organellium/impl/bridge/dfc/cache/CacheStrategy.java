package team.visceral.organellium.impl.bridge.dfc.cache;

/**
 * F8.4.D.11 — Selects the inline cache strategy used by the bytecode
 * fillArray() loop. Centralized as an enum so the bytecode generator
 * can dispatch on a single type and so future strategies (e.g. cell-array
 * cache, profiler-instrumented cache) are easy to add.
 *
 * <p>Each strategy is responsible for emitting:
 * <ol>
 *   <li>The cache field declaration + constructor initialization.</li>
 *   <li>The lookup code at the top of each fillArray iteration.</li>
 *   <li>The store code after each successful compute().</li>
 * </ol>
 * See {@link CacheFieldInitializer} and {@link CacheLoopEmitter}.</p>
 */
// [DELTA] — F8.4.D.11: cache strategy enum for bytecode dispatch.
public enum CacheStrategy {
    /**
     * No inline cache — every compute() call hits the AST traversal.
     * This is the v4 baseline. Useful as a control for benchmarking.
     */
    NONE,

    /**
     * HashMap keyed by (x, z) packed as long. This is the v6 default.
     * Effective when the same (x, z) is queried multiple times across
     * different Y values (cellHeight iterations in NoiseChunk.fillAllDirectly).
     * Hit rate: ~87% when cellWidth=4, cellHeight=8 (8/9 unique positions
     * are cache hits).
     */
    HASHMAP_XZ,

    /**
     * Future: dense 2D array cache (cellWidth x cellWidth). Lower overhead
     * than HashMap but requires knowing the cell dimensions at compile
     * time. Not yet implemented.
     */
    ARRAY_CELL
}