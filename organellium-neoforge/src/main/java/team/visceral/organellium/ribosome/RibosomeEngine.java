// [DELTA]
package team.visceral.organellium.ribosome;

/**
 * Ribosoma - motor FEATURES del worldgen (ADR 0010).
 *
 * <p>Centraliza los kill-switches del modulo. TODOS default OFF: el flag OFF
 * (o cualquier bail-out dentro del mixin) deja que vanilla corra su camino
 * normal - patron de Ferrumius (cancel solo con exito total).
 *
 * <p>REGLA: cada flag de aqui DEBE estar reenviado en el bloque explicito de
 * {@code organellium-neoforge/build.gradle.kts}; si no, Gradle no lo pasa al
 * juego y el A/B mide humo (bug historico de los 23 flags fantasma).
 */
public final class RibosomeEngine {

    private RibosomeEngine() {}

    /** H1: memo de structure-step map + int[] de features por (bioma-set, step). */
    public static boolean plannerEnabled() {
        return Boolean.getBoolean("organellium.ribosome.planner");
    }

    /** H2: placeWithContext sin pipelines de Stream (DFS identico, RNG igual). */
    public static boolean placeLoopEnabled() {
        return Boolean.getBoolean("organellium.ribosome.placeloop");
    }

    /**
     * H3: acceso directo a seccion cuando el bloque esta en el chunk central.
     *
     * <p><b>NO IMPLEMENTADA (auditado 2026-10-28).</b> Cero consumidores: esta bandera y su getter
     * existen, y nada los llama. Encenderla no hace NADA y un A/B contra ella mide dos veces el
     * mismo default (la clase de bug de los "23 flags fantasma" que este proyecto ya pago).
     *
     * <p>Lo que H3 pretendia arreglar sigue abierto y ahora tiene numero: los arboles cuestan
     * **722 us por colocacion** (censo F0-bis: 1327 ms, 38 % de FEATURES, 1838 arboles). La
     * hipotesis a probar es que un arbol hace cientos de `getBlockState` y cada uno resuelve chunk
     * en `WorldGenRegion`; el analogo de {@code WorldGenRegionHeightMemoMixin} pero para lecturas.
     * <b>Antes de escribirlo: instrumentar</b> (contar getBlockState por chunk), porque si el coste
     * viene de reintentos fallidos la memo no arregla nada. (x_x)
     */
    public static boolean regionIoEnabled() {
        return Boolean.getBoolean("organellium.ribosome.regionio");
    }

    /** H4: ore fast path - memo Java de TagMatchTest (seguro, neutro en perf). */
    public static boolean oreEnabled() {
        return Boolean.getBoolean("organellium.ribosome.ore");
    }

    /** Fase 1 (ADR 0011): OreFeature.doPlace ejecutado en Rust. */
    public static boolean oreRustEnabled() {
        return Boolean.getBoolean("organellium.ribosome.orerust");
    }

    /** true si cualquier componente del modulo esta activo (para diagnostics). */
    public static boolean anyEnabled() {
        return plannerEnabled() || placeLoopEnabled() || regionIoEnabled()
                || oreEnabled() || oreRustEnabled();
    }
}
