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

    public CompiledDensityFunction get(long hash) {
        return cache.get(hash);
    }

    public void put(long hash, CompiledDensityFunction compiled) {
        cache.put(hash, compiled);
    }

    public void clear() { cache.clear(); }
    public int size() { return cache.size(); }
}
