package team.visceral.organellium.impl.bridge.dfc;

import net.minecraft.world.level.levelgen.DensityFunction;
import team.visceral.organellium.impl.bridge.dfc.VanillaDfAst.*;

import java.util.ArrayList;
import java.util.List;

/**
 * Compiles a vanilla DF tree into a {@link CompiledDensityFunction}.
 *
 * <p>Flow:
 * <pre>
 *   vanilla DF root
 *     -> VanillaTreeWalker -> AstNode tree
 *     -> TreeHasher -> cache key (from raw AST)
 *     -> check CompilationCache
 *     -> if miss: AstOptimizer -> BytecodeGenerator -> CompiledDensityFunction
 * </pre>
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: compilador principal del DFC.
public final class VanillaTreeCompiler {

    private final CompilationCache cache;

    public VanillaTreeCompiler() {
        this.cache = new CompilationCache();
    }

    public CompiledDensityFunction compile(DensityFunction vanillaRoot) {
        if (!DfcConfig.enabled) return null;

        long totalStart = System.nanoTime();

        // F8.4.D.11: Invalidate cache if GENERATOR_VERSION has changed since the
        // last compile. This protects against stale CompilationCache entries that
        // point to old bytecode classes (which the ClassLoaderHelper.DEFINED cache
        // may still hold). Without this, a cache hit returns the OLD instance and
        // we never exercise the new cache inline code.
        if (cache.currentVersion() != CompiledClassName.GENERATOR_VERSION) {
            cache.clear();
            cache.setCurrentVersion(CompiledClassName.GENERATOR_VERSION);
        }

        // F8.4.D.7: Unwrap HolderHolder wrapper BEFORE walk/compile.
        // MC 1.21.1 wraps every router DF in HolderHolder (a trivial Holder<DensityFunction>
        // wrapper). The walker unwraps it during AST construction, so the AST itself
        // doesn't contain HolderHolder -- BUT the bytecode generated stores `vanillaRoot`
        // as ref_0 and uses it for OpaqueNode fallbacks. Without unwrapping, the holder
        // delegation overhead costs us 825k+ wrapper calls per fill (~3.82s on seed 1024).
        DensityFunction compileRoot = HolderHolderUnwrap.unwrap(vanillaRoot);
        if (compileRoot != vanillaRoot && DfcConfig.logCompilation) {
            System.out.println("[DFC] HolderHolder unwrapped: " + vanillaRoot.getClass().getSimpleName()
                + " -> " + compileRoot.getClass().getSimpleName());
        }

        // 1. Walk vanilla tree -> AST
        long walkStart = System.nanoTime();
        AstNode ast = VanillaTreeWalker.walk(compileRoot);
        long walkTime = System.nanoTime() - walkStart;
        if (ast == null) {
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] Walk returned null for: " + compileRoot.getClass().getSimpleName());
            }
            return null;
        }

        // 2. Check complexity bounds
        int nodeCount = VanillaTreeWalker.countNodes(ast);
        System.err.println("[DFC] compile: " + compileRoot.getClass().getSimpleName()
            + " -> " + ast.getClass().getSimpleName() + " (" + nodeCount + " nodes)");
        if (nodeCount < DfcConfig.MIN_NODES_TO_COMPILE) {
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] Tree too small (" + nodeCount + " nodes), skipping");
            }
            return null;
        }
        if (nodeCount > DfcConfig.MAX_NODES_TO_COMPILE) {
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] Tree too large (" + nodeCount + " nodes), skipping");
            }
            return null;
        }

        // 3. Hash raw AST -> cache key
        long hash = TreeHasher.hash(ast);
        CompiledDensityFunction cached = cache.get(hash);
        if (cached != null) {
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] Cache hit hash=" + Long.toHexString(hash)
                    + " (walk=" + (walkTime / 1000) + "us)");
            }
            return cached;
        }

        // 4. Optimize AST
        long optStart = System.nanoTime();
        AstNode optimized = AstOptimizer.optimize(ast);
        long optTime = System.nanoTime() - optStart;

        // 5. Collect all referenced objects (caches + noise holders) as fields
        List<Object> referencedObjects = new ArrayList<>();
        collectReferencedObjects(optimized, referencedObjects);
        Object[] refObjects = referencedObjects.toArray();

        if (DfcConfig.logCompilation) {
            System.err.println("[DFC] Compiling " + nodeCount + " nodes, "
                + refObjects.length + " refs, hash=" + Long.toHexString(hash));
            if (DfcConfig.logAst) {
                System.err.println("[DFC] AST: " + optimized);
            }
        }

        // 6. Generate bytecode
        // F8.4.D.8 Sprint 2.2: class name includes generator version to defeat stale cache.
        long genStart = System.nanoTime();
        String className = CompiledClassName.fromAstHash(hash);
        byte[] bytecode = BytecodeGenerator.generate(optimized, compileRoot, hash, refObjects, className);
        long genTime = System.nanoTime() - genStart;
        if (bytecode == null) {
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] Bytecode generation failed");
            }
            return null;
        }

        // 7. Load and instantiate
        long loadStart = System.nanoTime();
        Class<?> clazz = ClassLoaderHelper.defineClass(className, bytecode);
        long loadTime = System.nanoTime() - loadStart;
        if (clazz == null) {
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] Class loading failed for " + className
                    + " (" + bytecode.length + " bytes)");
            }
            return null;
        }

        try {
            CompiledDensityFunction compiled = (CompiledDensityFunction)
                clazz.getConstructor(DensityFunction.class, long.class, Object[].class)
                    .newInstance(compileRoot, hash, refObjects);

            cache.put(hash, compiled);

            long totalTime = System.nanoTime() - totalStart;
            if (DfcConfig.logCompilation) {
                System.out.println("[DFC] OK " + className
                    + " (" + bytecode.length + "B)"
                    + " walk=" + (walkTime / 1000) + "us"
                    + " opt=" + (optTime / 1000) + "us"
                    + " gen=" + (genTime / 1000) + "us"
                    + " load=" + (loadTime / 1000) + "us"
                    + " total=" + (totalTime / 1000) + "us");
            }

            return compiled;
        } catch (Exception e) {
            System.err.println("[DFC] Instantiation failed: " + e.getMessage());
            e.printStackTrace();
            return null;
        }
    }

    /** Collect all referenced objects (caches + noise holders + spline DFs + opaque DFs) from the AST. */
    private static void collectReferencedObjects(AstNode node, List<Object> result) {
        if (node == null) return;
        if (node instanceof CacheMarkerNode cm) {
            result.add(cm.vanillaCache());
        } else if (node instanceof NoiseNode n) {
            if (n.noise() != null && !result.contains(n.noise())) {
                result.add(n.noise());
            }
        } else if (node instanceof ShiftedNoiseNode sn) {
            if (sn.noise() != null && !result.contains(sn.noise())) {
                result.add(sn.noise());
            }
        } else if (node instanceof SplineNode s) {
            if (s.splineDf() != null && !result.contains(s.splineDf())) {
                result.add(s.splineDf());
            }
        } else if (node instanceof OpaqueNode o) {
            // F8.4.D: OpaqueNodes need their own vanilla DF reference for bypass
            if (o.vanillaDf() != null && !result.contains(o.vanillaDf())) {
                result.add(o.vanillaDf());
            }
        }
        for (AstNode child : node.children()) {
            collectReferencedObjects(child, result);
        }
    }

    public CompilationCache cache() {
        return cache;
    }
}
