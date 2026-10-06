// [DELTA]
package team.visceral.organellium.ribosome;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

/**
 * H1 de Ribosoma (ADR 0010): memo del plan de decoracion por (bioma-set, step).
 *
 * <p>Por que es seguro: vanilla sort-ea el int[] de features
 * ({@code Arrays.sort} en ChunkGenerator linea 385) asi que el resultado
 * depende SOLO del conjunto de biomas del chunk, no del orden de insercion del
 * ObjectArraySet. La clave exacta = (step, biome ids ordenados).
 *
 * <p>Logica pura sin MC: el productor inyecta el computo via {@link PlanComputer}.
 * ConcurrentHashMap porque con el motor las fases corren en varios workers.
 */
public final class DecorationPlanCache {

    /** Productor del plan para (step, biomeIds ordenados) cuando no esta cacheado. */
    @FunctionalInterface
    public interface PlanComputer {
        int[] compute(int step, int[] sortedBiomeIds);
    }

    private record PlanKey(int step, IntArrayList sortedBiomeIds) {}

    private final ConcurrentHashMap<PlanKey, int[]> plans = new ConcurrentHashMap<>();

    private DecorationPlanCache() {}

    /** Instancia por proceso (el registro de features es global al mundo). */
    public static final DecorationPlanCache INSTANCE = new DecorationPlanCache();

    /**
     * Devuelve el plan cacheado para (step, biomeIds) o lo computa una vez.
     * {@code biomeIds} puede venir desordenado; aqui se clona y ordena.
     */
    public int[] featuresFor(int step, int[] biomeIds, PlanComputer computer) {
        int[] sorted = biomeIds.clone();
        Arrays.sort(sorted);
        PlanKey key = new PlanKey(step, IntArrayList.wrap(sorted));
        return plans.computeIfAbsent(key, k -> computer.compute(k.step(), k.sortedBiomeIds().toIntArray()));
    }

    /** Cuantas claves hay (metrica / tests). */
    public int size() {
        return plans.size();
    }

    /** Invalidacion para datapack reload / cambio de registry (hoy no enganchado). */
    public void clear() {
        plans.clear();
    }
}
