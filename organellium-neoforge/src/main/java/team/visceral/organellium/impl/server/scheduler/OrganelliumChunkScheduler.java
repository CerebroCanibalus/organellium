// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] P2+P3 del scheduler completo: se es DUENO DEL FLUJO a nivel de STEP.
 * Ver `docs/perf/scheduler-design.md`.
 *
 * <h2>Por que a nivel de step</h2>
 * La unidad de vanilla (`ChunkGenerationTask`) tiene huella **12** (fan-out 11 + escritura 1,
 * medido): `scheduleLayer` empuja los steps de TODO el vecindario, asi que la tarea no es local y
 * paralelizarla obliga a excluir vecindarios enteros, que es prohibir el paralelismo
 * (`parallelism` 0.43 vs 2.10). Aca se dirige **un step de UN chunk** por vez; los vecinos avanzan
 * con SUS PROPIAS tareas.
 *
 * <h2>Que se reusa de vanilla (no se reescribe el chunk system)</h2>
 * `ChunkGenerationTask` para descubrimiento, `targetStatus` (public final) y SU cache
 * ({@code StaticCache2D}, obtenido por reflexion: es quien tiene las referencias de
 * `acquireGeneration` contadas, asi que el lookup de vecinos va por ahi y no vuelve a adquirir).
 * Y `GenerationChunkHolder.applyStep` (AT) que hace acquireStatusBump + ChunkMap.applyStep +
 * completeFuture. Futuros, persistencia y ChunkHolder son los de vanilla.
 *
 * <h2>Las dos unicas condiciones para despachar</h2>
 * <ol>
 *   <li><b>El DAG</b> ({@link ChunkStepGraph#ready}): el chunk en su status padre y los anillos
 *       vecinos en lo que pida la lista acumulada.</li>
 *   <li><b>El orden de color</b> ({@link #colorOrderSatisfied}) para los steps que escriben a
 *       vecinos (hoy solo FEATURES, radio 1): antes de arrancar, los vecinos en conflicto con
 *       COLOR MENOR tienen que haber COMPLETADO ese mismo step. Local (sin barrera global),
 *       estricto (sin ciclos) y deja el resultado determinado: los escritores de un chunk se
 *       ordenan siempre igual.</li>
 * </ol>
 *
 * <p><b>Los fences NO hacen falta</b> (P4 se cae entero): el DAG ya exige que los vecinos a radio
 * 1 esten en >= CARVERS antes de un FEATURES, o sea que sus escrituras de radio 0 ya terminaron.
 * Y dentro del disco de radio 2r no hay dos chunks del mismo color (solo el propio), asi que dos
 * vecinos nunca escriben a la vez.</p>
 */
public final class OrganelliumChunkScheduler {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Scheduler");

    /** Kill switch: default OFF. */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.scheduler");

    private static final long TELEMETRY_EVERY = 2000;

    private static final OrganelliumChunkScheduler INSTANCE = new OrganelliumChunkScheduler();

    private static final Field CACHE_FIELD = findCacheField();

    /** Steps EN VUELO, por chunk. Evita despachar dos veces el mismo step. */
    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();

    /** Task por chunk: da el targetStatus Y el cache con las referencias contadas. */
    private final Map<Long, ChunkGenerationTask> tasks = new ConcurrentHashMap<>();

    /** El chunk map de la dimension; estable durante la sesion. */
    private volatile GeneratingChunkMap chunkMap;

    public final LongAdder dispatched = new LongAdder();
    public final LongAdder blockedByDag = new LongAdder();
    public final LongAdder blockedByColor = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failed = new LongAdder();
    public final LongAdder alreadyDone = new LongAdder();

    private final AtomicBoolean signalLogged = new AtomicBoolean();

    private OrganelliumChunkScheduler() {
    }

    public static OrganelliumChunkScheduler getInstance() {
        return INSTANCE;
    }

    private static Field findCacheField() {
        try {
            Field f = ChunkGenerationTask.class.getDeclaredField("cache");
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            LOGGER.error("[Scheduler] sin acceso a ChunkGenerationTask.cache: el scheduler no "
                    + "puede ejecutar steps", t);
            return null;
        }
    }

    /**
     * Descubre trabajo. Se llama desde el server thread con la lista que vanilla habria dirigido.
     * No hace trabajo pesado: registra el task y evalua si su proximo step ya se puede despachar.
     */
    public void accept(GeneratingChunkMap chunkMap, List<ChunkGenerationTask> pending) {
        this.chunkMap = chunkMap;
        if (ENABLED && signalLogged.compareAndSet(false, true)) {
            LOGGER.info("[MixinGate] ChunkScheduler APLICADO (flag organellium.scheduler=true)");
        }
        for (ChunkGenerationTask task : pending) {
            tasks.put(task.getCenter().getPos().toLong(), task);
            drive(task);
        }
        long d = dispatched.sum();
        if (d >= TELEMETRY_EVERY && d % TELEMETRY_EVERY < 16) {
            LOGGER.info(telemetry());
        }
    }

    private void drive(ChunkGenerationTask task) {
        GenerationChunkHolder holder = task.getCenter();
        ChunkStatus target = task.targetStatus;
        if (holder == null || target == null) {
            return;
        }
        ChunkStatus own = holder.getPersistedStatus();
        if (own == null) {
            own = ChunkStatus.EMPTY;
        }
        if (own.isOrAfter(target)) {
            alreadyDone.increment();
            return;
        }
        int nextIndex = own.getIndex() + 1;
        List<ChunkStatus> all = ChunkStatus.getStatusList();
        if (nextIndex >= all.size()) {
            return;
        }
        ChunkStatus next = all.get(nextIndex);
        ChunkPos pos = holder.getPos();
        long key = pos.toLong();
        if (inFlight.contains(key)) {
            return;
        }

        StaticCache2D<GenerationChunkHolder> cache = cacheOf(task);
        if (cache == null) {
            return;
        }
        ChunkStepGraph.NeighborLookup lookup = (x, z) -> {
            GenerationChunkHolder h = cache.get(x, z);
            return h == null ? null : h.getPersistedStatus();
        };

        if (!ChunkStepGraph.ready(next, pos.x, pos.z, lookup)) {
            blockedByDag.increment();
            return;
        }
        if (!colorOrderSatisfied(next, pos.x, pos.z, lookup)) {
            blockedByColor.increment();
            return;
        }

        inFlight.add(key);
        dispatched.increment();
        final ChunkStatus step = next;
        try {
            holder.applyStep(ChunkStepGraph.generationStep(step), chunkMap, cache)
                    .whenComplete((result, error) -> {
                        inFlight.remove(key);
                        if (error != null) {
                            failed.increment();
                            LOGGER.error("[Scheduler] step {} de {} fallo", step, pos, error);
                            return;
                        }
                        completed.increment();
                        pokeAround(pos);
                    });
        } catch (Throwable t) {
            inFlight.remove(key);
            failed.increment();
            LOGGER.error("[Scheduler] no se pudo despachar {} en {}", step, pos, t);
        }
    }

    /**
     * Orden de color para los steps que escriben a vecinos.
     *
     * <p>Regla LOCAL: antes de arrancar, todo vecino en conflicto (Chebyshev <= 2r) con color
     * MENOR debe haber COMPLETADO este mismo step. Comparar por color alcanza porque dentro del
     * disco de radio 2r no hay dos chunks del mismo color: el orden de color es ESTRICTO sobre
     * los que se pisan (sin ciclos) y deja siempre el mismo terreno.</p>
     */
    private boolean colorOrderSatisfied(ChunkStatus status, int cx, int cz,
                                        ChunkStepGraph.NeighborLookup lookup) {
        int writeRadius = ChunkStepGraph.writeRadius(status);
        if (writeRadius <= 0) {
            return true;
        }
        int conflictRadius = 2 * writeRadius;
        int myColor = ChunkStepGraph.colorOf(cx, cz, writeRadius);
        for (int dx = -conflictRadius; dx <= conflictRadius; dx++) {
            for (int dz = -conflictRadius; dz <= conflictRadius; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (ChunkStepGraph.colorOf(cx + dx, cz + dz, writeRadius) >= myColor) {
                    continue;
                }
                ChunkStatus theirs = lookup.statusAt(cx + dx, cz + dz);
                if (theirs == null || theirs.isBefore(status)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Al completar un step, los chunks que pueden habilitarse son los que lo requeririan. */
    private void pokeAround(ChunkPos pos) {
        int radius = ChunkStepGraph.maxDependentsRadius();
        for (int dx = -radius; dx <= radius; dx++) {
            for (int dz = -radius; dz <= radius; dz++) {
                ChunkGenerationTask task = tasks.get(ChunkPos.asLong(pos.x + dx, pos.z + dz));
                if (task != null) {
                    drive(task);
                }
            }
        }
    }

    private static StaticCache2D<GenerationChunkHolder> cacheOf(ChunkGenerationTask task) {
        if (CACHE_FIELD == null) {
            return null;
        }
        try {
            @SuppressWarnings("unchecked")
            StaticCache2D<GenerationChunkHolder> cache =
                    (StaticCache2D<GenerationChunkHolder>) CACHE_FIELD.get(task);
            return cache;
        } catch (Throwable t) {
            return null;
        }
    }

    public String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[Scheduler] despachados=%d completados=%d fallidos=%d enVuelo=%d "
                        + "bloqueadosDag=%d bloqueadosColor=%d yaHechos=%d chunks=%d",
                dispatched.sum(), completed.sum(), failed.sum(), inFlight.size(),
                blockedByDag.sum(), blockedByColor.sum(), alreadyDone.sum(), tasks.size());
    }
}
