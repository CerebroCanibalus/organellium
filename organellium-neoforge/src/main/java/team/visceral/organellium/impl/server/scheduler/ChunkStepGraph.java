// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.jetbrains.annotations.Nullable;

/**
 * [DELTA] P1 del scheduler completo: EL DAG, leido de la propia piramide de vanilla.
 * Ver `docs/perf/scheduler-design.md`.
 *
 * <h2>Por que se LEE y no se deriva</h2>
 * La lista que manda es {@code ChunkStep.accumulatedDependencies()}: "todo chunk a Chebyshev <= r
 * debe estar en >= get(r)". Es ACUMULADA (los radios componen transitivamente:
 * {@code ChunkStep.Builder.buildAccumulatedDependencies} desplaza el radio del padre y mergea con
 * {@code ChunkStatus.max}), asi que el requerimiento DIRECTO no es el techo. Dos derivaciones a
 * mano dieron 8 y despues 9 contra un **real de 11**: esto no se calcula a mano, se lee.
 *
 * <p>La lista es MONOTONA en r, asi que alcanza con recorrer los ANILLOS (8d lookups) y no el
 * cuadrado lleno ((2d+1)^2).</p>
 */
public final class ChunkStepGraph {

    /**
     * [DELTA] Acceso al estado persistido de un chunk vecino. null = no existe todavia.
     */
    @FunctionalInterface
    public interface NeighborLookup {
        @Nullable
        ChunkStatus statusAt(int chunkX, int chunkZ);

        /**
         * Demanda maxima del scheduler para ese vecino (null = el scheduler jamas lo
         * despachara alla). Se usa para NO esperar eternamente a un chunk que nunca llegara
         * al status requerido (fix P6: el gate de color exigia FEATURES a vecinos cuya
         * demanda maxima era BIOMES -> deadlock de 2.1M bloqueos).
         */
        @Nullable
        default ChunkStatus demandAt(int chunkX, int chunkZ) {
            return null;
        }
    }

    private ChunkStepGraph() {
    }

    /**
     * Radio maximo al que cualquier status puede ser requerido por algun step: es el anillo que
     * hay que re-evaluar cuando un chunk completa un status (sus dependientes pueden habilitarse).
     */
    public static int maxDependentsRadius() {
        return MAX_ACCUMULATED_RADIUS;
    }

    /** El radio acumulado maximo de la piramide de generacion (medido: 11 para 1.21.1). */
    private static final int MAX_ACCUMULATED_RADIUS = computeMaxAccumulatedRadius();

    private static int computeMaxAccumulatedRadius() {
        int max = 0;
        for (ChunkStatus target : ChunkStatus.getStatusList()) {
            max = Math.max(max, maxDependencyRadius(target));
        }
        return max;
    }

    public static ChunkStep generationStep(ChunkStatus target) {
        return ChunkPyramid.GENERATION_PYRAMID.getStepTo(target);
    }

    public static ChunkDependencies requirements(ChunkStatus target) {
        return generationStep(target).accumulatedDependencies();
    }

    /** Radio de escritura del step: -1 = sin escrituras, 0 = solo su chunk, >0 = toca vecinos. */
    public static int writeRadius(ChunkStatus target) {
        return generationStep(target).blockStateWriteRadius();
    }

    /** Radio maximo de dependencia: el presupuesto de cache que necesita el step. */
    public static int maxDependencyRadius(ChunkStatus target) {
        return Math.max(0, requirements(target).size() - 1);
    }

    /**
     * Se puede ejecutar el step a {@code target} en (cx,cz)?
     *
     * <p>Dos condiciones: (a) la CADENA propia -el chunk esta en el status padre y todavia no
     * alcanzo el objetivo- y (b) los requisitos del DAG sobre los anillos vecinos.</p>
     *
     * <p>(a) no se puede sacar de la lista: el requerimiento del padre vive en el indice del
     * padre, no en el 0, asi que mirarla sola dejaria correr un step sobre un chunk que no
     * alcanzo su padre.</p>
     */
    public static boolean ready(ChunkStatus target, int cx, int cz, NeighborLookup lookup) {
        // OJO: getPersistedStatus() devuelve null para un chunk que TODAVIA NO EMPEZO. Vanilla lo
        // trata como "hay que generarlo" (`chunkstatus != null && ...`), NO como "no esta listo".
        // Tratarlo como no-listo es un deadlock de una linea: todos los chunks arrancan en null,
        // asi que ninguno es nunca ready. Medido 2026-09-21 (debug run 5): 73 s con enVuelo=0.
        ChunkStatus ownRaw = lookup.statusAt(cx, cz);
        if (ownRaw == null) {
            // Fresco: el step EMPTY nunca corrio, asi que lo UNICO despachable es la raiz
            // EMPTY. La convencion null->EMPTY de mas abajo (deps "se va a generar") NO sirve
            // para la CADENA de dispatch: null = "nada empezado" y aplicar structure_starts
            // ahi rompe acquireStatusBump (P6 2026-10-05).
            return target == ChunkStatus.EMPTY;
        }
        if (ownRaw.isOrAfter(target) || ownRaw.isBefore(target.getParent())) {
            return false;
        }
        ChunkDependencies deps = requirements(target);
        for (int d = 1; d < deps.size(); d++) {
            ChunkStatus need = deps.get(d);
            for (int dx = -d; dx <= d; dx++) {
                for (int dz = -d; dz <= d; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != d) {
                        continue; // solo el anillo
                    }
                    ChunkStatus raw = lookup.statusAt(cx + dx, cz + dz);
                    ChunkStatus s = raw == null ? ChunkStatus.EMPTY : raw;
                    if (s.isBefore(need)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * Diagnostico de bloqueos (P6): replica las condiciones de {@link #ready} pero reporta la
     * PRIMERA condicion fallida. Se invoca solo en la ruta de bloqueo (muestreada).
     *
     * @return null = listo; si no, descripcion del primer impedimento.
     */
    public static String readyDiag(ChunkStatus target, int cx, int cz, NeighborLookup lookup) {
        ChunkStatus ownRaw = lookup.statusAt(cx, cz);
        if (ownRaw == null) {
            return target == ChunkStatus.EMPTY ? null : "fresco sin EMPTY (target=" + target + ")";
        }
        if (ownRaw.isOrAfter(target)) {
            return "ya paso (own=" + ownRaw + " target=" + target + ")";
        }
        if (ownRaw.isBefore(target.getParent())) {
            return "cadena own=" + ownRaw + " parent=" + target.getParent();
        }
        ChunkDependencies deps = requirements(target);
        for (int d = 1; d < deps.size(); d++) {
            ChunkStatus need = deps.get(d);
            for (int dx = -d; dx <= d; dx++) {
                for (int dz = -d; dz <= d; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != d) {
                        continue;
                    }
                    ChunkStatus raw = lookup.statusAt(cx + dx, cz + dz);
                    ChunkStatus s = raw == null ? ChunkStatus.EMPTY : raw;
                    if (s.isBefore(need)) {
                        return "anillo d=" + d + " need=" + need
                                + " vecino=(" + (cx + dx) + "," + (cz + dz) + ") own=" + s
                                + (raw == null ? " SIN-HOLDER" : "");
                    }
                }
            }
        }
        return null;
    }

    /**
     * Colores del grid para los steps que escriben a vecinos: {@code (2r+1)^2}.
     *
     * <p>Dos chunks a Chebyshev <= 2r comparten region de escritura, y un bloque de (2r+1)^2 es un
     * CLIQUE -> ese es el numero minimo de colores. Para r=1: 9. Dos chunks del mismo color
     * distan >= 2r+1 en AMBOS ejes, asi que nunca interactuan: cualquier orden dentro de una ronda
     * da el mismo terreno (paralelo Y determinista).</p>
     */
    public static int colorCount(int writeRadius) {
        int n = 2 * writeRadius + 1;
        return n * n;
    }

    public static int colorOf(int cx, int cz, int writeRadius) {
        int n = 2 * writeRadius + 1;
        return Math.floorMod(cx, n) * n + Math.floorMod(cz, n);
    }
}
