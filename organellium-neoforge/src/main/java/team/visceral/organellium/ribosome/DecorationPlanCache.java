// [DELTA]
package team.visceral.organellium.ribosome;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * H1 de Ribosoma (ADR 0010): memo del plan de decoracion por (bioma-set, step).
 *
 * <p>Por que es seguro: vanilla sort-ea el int[] de features
 * ({@code Arrays.sort} en ChunkGenerator linea 385) asi que el resultado
 * depende SOLO del conjunto de biomas del chunk, no del orden de insercion del
 * ObjectArraySet. Clave exacta = (step, Set<Holder<Biome>>) con igualdad de
 * conjuntos (Set.equals) - el callante pasa el ObjectArraySet que vanilla ya
 * construyo (cero alloc extra); el valor se computa UNA vez por clave nueva.
 *
 * <p>Las claves viejas (holder de otro datapack) no se reutilizan porque la
 * igualdad es por elemento/identidad del holder: solo quedan entradas muertas
 * en memoria, jamas un cache hit erroneo. ConcurrentHashMap porque con el
 * motor las fases corren en varios workers.
 */
public final class DecorationPlanCache {

    /** Productor del plan para (step, biomeSet) cuando no esta cacheado. */
    @FunctionalInterface
    public interface PlanComputer {
        int[] compute(int step, Set<?> biomeSet);
    }

    private record PlanKey(int step, Set<?> biomeSet) {}

    private final ConcurrentHashMap<PlanKey, int[]> plans = new ConcurrentHashMap<>();

    private DecorationPlanCache() {}

    /** Instancia por proceso (el registro de features es global al mundo). */
    public static final DecorationPlanCache INSTANCE = new DecorationPlanCache();

    /**
     * Devuelve el plan cacheado para (step, biomeSet) o lo computa una vez.
     * El array devuelto es DE SOLO LECTURA (compartido entre chunks).
     */
    public int[] featuresFor(int step, Set<?> biomeSet, PlanComputer computer) {
        PlanKey key = new PlanKey(step, biomeSet);
        int[] cached = plans.get(key);
        if (cached != null) {
            if (RibosomeStats.ENABLED) {
                RibosomeStats.PLAN_HITS.increment();
            }
            return cached;
        }
        if (RibosomeStats.ENABLED) {
            RibosomeStats.PLAN_MISSES.increment();
        }
        int[] computed = computer.compute(step, biomeSet);
        plans.put(key, computed);
        return computed;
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
