package team.visceral.organellium.impl.bridge.dfc;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Caches compiled DF classes by tree structure hash.
 *
 * <p>Key: structural hash of the DF tree (NOT chunk position/seed).
 * Value: the CompiledDensityFunction instance (reusable across chunks).</p>
 *
 * <p>F8.4.1 DFC — Density Function Compiler (2026-08-18).</p>
 */
// [DELTA] — F8.4.1: cache de compilación para el DFC.
public final class CompilationCache {

    private final ConcurrentHashMap<Long, CompiledDensityFunction> cache = new ConcurrentHashMap<>();

    // F8.4.D.11: track the GENERATOR_VERSION at the time the cache was created
    // / last invalidated. When VanillaTreeCompiler sees a version mismatch, it
    // calls clear() and setCurrentVersion() — see VanillaTreeCompiler.compile().
    private volatile int currentVersion = -1;

    public CompiledDensityFunction get(long hash) {
        return cache.get(hash);
    }

    public void put(long hash, CompiledDensityFunction compiled) {
        cache.put(hash, compiled);
    }

    public void clear() { cache.clear(); }
    public int size() { return cache.size(); }

    public int currentVersion() { return currentVersion; }
    public void setCurrentVersion(int v) { this.currentVersion = v; }
}
