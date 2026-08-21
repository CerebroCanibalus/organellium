package team.visceral.organellium.impl.bridge.dfc;

/**
 * Computes the runtime class name for a CompiledDF.
 *
 * <p><b>Problem solved</b> (F8.4.D.8 Sprint 2.2): the runtime cache
 * ({@link ClassLoaderHelper#DEFINED}) persists across JVM runs (the classloader
 * is reused by Gradle). If the bytecode generator changes between runs, classes
 * with the same AST hash get new bytecode but the cache returns the OLD class.
 * That stale class may reference fields or methods that no longer exist in the
 * current bytecode generator (e.g., our Sprint 2.1 sharedSpc field).</p>
 *
 * <p><b>Fix</b>: include a {@link #GENERATOR_VERSION} constant in the class name.
 * When the bytecode generator changes in an incompatible way (new fields, removed
 * fields, changed method signatures), bump the version → cache miss → fresh class.
 * Same version + same AST → cache hit → fast reuse.</p>
 *
 * <p>Tradeoff: when the version is bumped, every cached class is regenerated
 * (~ms per class). Acceptable — this happens at most once per deploy, not per run.</p>
 *
 * <p>Why not include a bytecode hash directly? Because the bytecode uses the class
 * name internally for field/method references; renaming would require rewriting
 * every reference, which is much more work than bumping a constant.</p>
 */
// [DELTA] — F8.4.D.8 Sprint 2.2: generator version in class name to defeat stale cache.
//
// Bump this constant whenever the bytecode generator changes in an incompatible way:
//   - new instance fields
//   - removed instance fields
//   - changed method signatures of generated methods
//
// Compatible changes that do NOT require a bump:
//   - changes inside method bodies (the bytecode bytes differ but the class shape is the same)
//   - adding new methods (but the new method won't be invoked by old code)
public final class CompiledClassName {

    /**
     * Generator version. Bump when bytecode class shape changes incompatibly.
     * History:
     *   v1: initial DFC bytecode (pre-Sprint 2.2)
     *   v2: F8.4.D.8 Sprint 2.2 — added version-aware class name; class shape unchanged
     *        from v1, but bumping to invalidate any stale v1 classes from previous runs
     *   v3: F8.4.D.9 Sprint 2 — 4x unrolled fillArray loop; class shape unchanged
     *        from v2 (added an unrolled loop + residue loop), bumping to invalidate
     *        any stale v2 classes
     *   v4: F8.4.D.9 Sprint 2.1 — 4x unrolling REVERTED (made things 5x larger bytecode,
     *        exceeded JIT inlining budget); class shape reverted to v2 simple loop
     *   v5: F8.4.D.11 — CLEANUP. Removed unused cache2d_/cacheOnce_/cacheAllInCell_
     *        fields + lazy cachesInitialized init from bytecode. These were dead code
     *        (the CacheMarkerNode never appears in the AST because vanilla applies
     *        caches externally via NoiseChunk.wrapNew()). Also removed per-iteration
     *        println timing (Sprint 2.1 reverted). Class shape: simpler.
     *   v6: F8.4.D.11 — FAILED INTEGRATION. Added loopCache field + constructor
     *        init, fillArray() with cache lookup/store. BROKE bytecode generation
     *        with "Index -1 out of bounds for length 1" (ASM local-slot accounting
     *        with COMPUTE_FRAMES when KEY_LOCAL=11 is used early in the method body).
     *        REVERTED to v5 with CacheStrategy.NONE; field is still declared
     *        but no-op (so bytecode shape matches v5 minus one field declaration).
     *   v7: F8.4.D.11 — RECOVERY. Restored v5 behavior (no cache field, no cache
     *        init) plus invalidated stale v6/v7 classes from ClassLoaderHelper
     *        cache. Generator now also invalidates CompilationCache on version
     *        mismatch (see VanillaTreeCompiler.compile()).
     */
    public static final int GENERATOR_VERSION = 7;

    private CompiledClassName() {}

    /** Make a class name from an AST hash. Includes generator version to defeat stale cache. */
    public static String fromAstHash(long astHash) {
        return "CompiledDF_v" + GENERATOR_VERSION + "_" + Long.toHexString(astHash);
    }
}
