// [DELTA] Organellium (2026-09-21) - Module: neoforge
//
// [ESTADO 2026-10-07 - ADR 0012 F1]: DES-CABLEADO. El modelo de este archivo
// (demanda/cierre de DAG + readiness por chunk + sweep/pokes) es el P2/P3 que
// P6 REFUTO a escala (sinHolder -> borde de ventana bloqueado -> unload 97%).
// El wiring de `organellium.scheduler` paso a `LayerScheduler` (modelo de
// CAPAS de vanilla + orden propio). Se conserva como referencia para F2
// (criticidad: ChunkStepGraph requirements/colorOf siguen siendo la fuente del
// grafo). NO re-cablear sin leer el veredicto P6 en docs/perf/scheduler-design.md.
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.util.StaticCache2D;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] Scheduler completo: se es DUENO DEL FLUJO a nivel de STEP. Ver
 * `docs/perf/scheduler-design.md`.
 *
 * <h2>DEMAND-DRIVEN, no wait-driven (la leccion del primer debug run)</h2>
 * El primer intento esperaba que los vecinos YA estuvieran en el status requerido. No funciona:
 * en un mundo nuevo los vecinos no tienen ticket y NO EXISTEN, asi que ningun chunk era ready
 * nunca -> 0% clavado. <b>El fan-out de `scheduleLayer` no solo amplifica: CREA el trabajo que
 * falta.</b> Aca eso se reemplaza por una DEMANDA explicita: al pedir un status para un chunk se
 * propaga el CIERRE DE DEPENDENCIAS del DAG (cada anillo pide `deps.get(d)` a sus vecinos, que a
 * su vez piden lo suyo), todo con una pila explicita y sin recursion.
 *
 * <h2>Que se reusa de vanilla</h2>
 * `ChunkGenerationTask` para descubrimiento y `targetStatus` (public final), su cache
 * `StaticCache2D` (por reflexion; ahi las referencias de `acquireGeneration` ya estan contadas),
 * y `GenerationChunkHolder.applyStep` (AT). Futuros, persistencia y ChunkHolder son de vanilla.
 *
 * <h2>Las dos condiciones para despachar, las dos LOCALES</h2>
 * El DAG ({@link ChunkStepGraph#ready}) y el orden de color ({@link #colorOrderSatisfied}) para
 * los steps que escriben a vecinos. Sin locks, sin fences, sin exclusion espacial: la proteccion
 * es la geometria.
 */
public final class OrganelliumChunkScheduler {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Scheduler");

    /** Kill switch: default OFF. */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.scheduler");

    private static final int SWEEP_BUDGET = 512;
    private static final int POKE_RADIUS = 2;
    private static final long TELEMETRY_EVERY = 500;
    /** Cota del cierre: una demanda no puede crecer sin fin (proteccion contra cuelgues). */
    private static final int MAX_DEMANDS = 65536;

    private static final OrganelliumChunkScheduler INSTANCE = new OrganelliumChunkScheduler();

    private static final Field CACHE_FIELD = findCacheField();

    private final Set<Long> inFlight = ConcurrentHashMap.newKeySet();
    /** Status REQUERIDO por chunk: tickets de vanilla + cierre del DAG. */
    private final Map<Long, ChunkStatus> demands = new ConcurrentHashMap<>();
    /** Cache por chunk (contiene las referencias contadas del vecindario). */
    private final Map<Long, StaticCache2D<GenerationChunkHolder>> caches = new ConcurrentHashMap<>();
    /** Cola de re-evaluacion (completados + vecinos). */
    private final java.util.concurrent.ConcurrentLinkedQueue<Long> pokes =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private final AtomicInteger sweepCursor = new AtomicInteger();

    public final LongAdder dispatched = new LongAdder();
    public final LongAdder blockedByDag = new LongAdder();
    public final LongAdder blockedByColor = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failed = new LongAdder();
    public final LongAdder closuresAdded = new LongAdder();

    private volatile ChunkMap chunkMap;
    private final AtomicBoolean signalLogged = new AtomicBoolean();

    /**
     * Rate-limit de errores de dispatch (P6 2026-10-05). El catch de {@code drive()} se
     * reintenta en CADA sweep por tick; con stacktrace completo escribio 3GB de log en
     * 3 minutos. Primeros 3 errores con stack, despues 1 stack por cada 1000.
     */
    private final java.util.concurrent.atomic.AtomicLong errorCount =
            new java.util.concurrent.atomic.AtomicLong();

    // ---- Diagnostico de bloqueos (P6): donde se queda la cadena y por que ----
    /** Chunks demandados sin holder visible (fuera de ticket): jamas se generan. */
    private final LongAdder sinHolder = new LongAdder();

    /** Rechazos del gate de tickets de vanilla (isStatusDisallowed): no son progreso. */
    private final LongAdder fueraDeRango = new LongAdder();

    /** Futures que completaron con resultado fallido (UNLOADED) — tampoco son progreso. */
    private final LongAdder rechazados = new LongAdder();

    /**
     * Tasks aceptadas pendientes de liberar su CLAIM (fix P6). Vanilla hace
     * {@code releaseClaim()} = {@code cache.forEach(releaseGeneration)} cuando la task alcanza
     * su target; nosotros nunca ejecutamos la task, asi que sin este release
     * {@code generationRefCount} queda >0 para siempre y {@code processUnloads} skipea cada
     * chunk ({@code if (refcount != 0) continue}) -> toDrop indrenable -> stopServer girando
     * en el shutdown (medido con jstack 2026-10-05).
     */
    private record Claimed(ChunkGenerationTask task, StaticCache2D<GenerationChunkHolder> cache) {
    }

    private final Map<Long, List<Claimed>> claims = new ConcurrentHashMap<>();

    /**
     * Holder por chunk con STICKINESS (fix P6): el mapa visible de vanilla RECORTA chunks
     * durante la corrida (medido: sinHolder 0 -> 2688 mientras los 529 tenian holder al
     * despachar EMPTY). Sin esta cache, un chunk reclamado por la task pero ya no visible se
     * leia como "SIN-HOLDER" y bloqueaba los anillos de sus vecinos para siempre.
     */
    private final Map<Long, GenerationChunkHolder> holderCache = new ConcurrentHashMap<>();


    /** Despachos por status (indice = ChunkStatus.getIndex()). */
    private final LongAdder[] dispatchedByStatus = new LongAdder[ChunkStatus.getStatusList().size()];

    /** Muestreo de la PRIMERA razon de bloqueo (1 de cada 256 bloques). */
    private volatile String lastDagBlock;
    private volatile String lastColorBlock;
    private long dagBlockSamples;
    private long colorBlockSamples;

    private OrganelliumChunkScheduler() {
        for (int i = 0; i < dispatchedByStatus.length; i++) {
            dispatchedByStatus[i] = new LongAdder();
        }
    }

    private final java.util.concurrent.atomic.AtomicLong acceptCount =
            new java.util.concurrent.atomic.AtomicLong();

    public static OrganelliumChunkScheduler getInstance() {
        return INSTANCE;
    }

    private static Field findCacheField() {
        try {
            Field f = ChunkGenerationTask.class.getDeclaredField("cache");
            f.setAccessible(true);
            return f;
        } catch (Throwable t) {
            LOGGER.error("[Scheduler] sin acceso a ChunkGenerationTask.cache", t);
            return null;
        }
    }

    /** Pulso por tick. Se llama SIEMPRE, aun con la lista de tasks vacia. */
    public void accept(ChunkMap map, List<ChunkGenerationTask> pending) {
        this.chunkMap = map;
        if (ENABLED && signalLogged.compareAndSet(false, true)) {
            LOGGER.info("[MixinGate] ChunkScheduler APLICADO (flag organellium.scheduler=true)");
        }
        for (ChunkGenerationTask task : pending) {
            long key = task.getCenter().getPos().toLong();
            StaticCache2D<GenerationChunkHolder> cache = cacheOf(task);
            if (cache != null) {
                caches.put(key, cache);
                // Registrar el claim de esta task (ya hizo acquireGeneration en su creacion)
                // para poder liberarlo como hace vanilla en releaseClaim() (fix P6).
                claims.computeIfAbsent(key, k -> new ArrayList<>()).add(new Claimed(task, cache));
            }
            demand(key, task.targetStatus);
        }
        // Instrumentacion de arranque: sin esto, un cuelgue dentro de accept() es invisible.
        // RATE-LIMIT (P6): durante un bloqueo el server thread gira en managedBlock y llama
        // accept() ~1000 veces/s — con log por accept se generaron 15MB en 3 minutos.
        long accepts = acceptCount.incrementAndGet();
        if (!pending.isEmpty() || accepts % 200 == 0) {
            LOGGER.info("[Scheduler] accept: tasks={} demanda={} cierre={} enVuelo={}",
                    pending.size(), demands.size(), closuresAdded.sum(), inFlight.size());
        }
        long t0 = System.nanoTime();
        // Barrido rotativo: es el latido que re-evalua lo que el cierre habilito.
        sweep();
        drainPokes();
        double sweepMs = (System.nanoTime() - t0) / 1_000_000.0;
        if (sweepMs > 50.0) {
            LOGGER.warn("[Scheduler] el tick de scheduling tardo {} ms (demanda={})",
                    String.format(java.util.Locale.ROOT, "%.1f", sweepMs), demands.size());
        }
        // Latido visible: con el gate puesto solo en `dispatched`, un deadlock con 0 despachos no
        // loguea NADA (paso en el debug run 5). Ahora se loguea cada N accepts.
        if (accepts % 200 == 0) {
            LOGGER.info(telemetry());
        }
        long d = dispatched.sum();
        if (d >= TELEMETRY_EVERY && d % TELEMETRY_EVERY < 8) {
            LOGGER.info(telemetry());
        }
    }

    /**
     * Registra la demanda y propaga el CIERRE del DAG a los vecinos.
     *
     * <p>Iterativo (pila explicita): el cierre de un chunk es un area de radio 11 y recursar
     * eso por nivel de status se come la pila.</p>
     */
    private void demand(long seedKey, ChunkStatus seedStatus) {
        ArrayDeque<long[]> stack = new ArrayDeque<>();
        // [key(2 longs implicitos)] -> usamos dos colas paralelas por simplicidad: key + status idx
        stack.push(new long[]{seedKey, seedStatus.getIndex()});
        while (!stack.isEmpty()) {
            long[] item = stack.pop();
            long key = item[0];
            ChunkStatus status = ChunkStatus.getStatusList().get((int) item[1]);
            ChunkStatus prev = demands.get(key);
            if (prev != null && !status.isAfter(prev)) {
                continue;
            }
            if (demands.size() >= MAX_DEMANDS && prev == null) {
                continue; // cota de seguridad: no crecer sin fin
            }
            demands.put(key, status);
            ChunkDependencies deps = ChunkStepGraph.requirements(status);
            int cx = ChunkPos.getX(key);
            int cz = ChunkPos.getZ(key);
            for (int d = 1; d < deps.size(); d++) {
                ChunkStatus need = deps.get(d);
                for (int dx = -d; dx <= d; dx++) {
                    for (int dz = -d; dz <= d; dz++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != d) {
                            continue;
                        }
                        long nk = ChunkPos.asLong(cx + dx, cz + dz);
                        ChunkStatus np = demands.get(nk);
                        if (np == null || need.isAfter(np)) {
                            closuresAdded.increment();
                            stack.push(new long[]{nk, need.getIndex()});
                        }
                    }
                }
            }
        }
    }

    private void sweep() {
        List<Long> keys = new ArrayList<>(demands.keySet());
        int n = keys.size();
        if (n == 0) {
            return;
        }
        int start = Math.floorMod(sweepCursor.getAndAdd(SWEEP_BUDGET), n);
        for (int i = 0; i < Math.min(SWEEP_BUDGET, n); i++) {
            drive(keys.get((start + i) % n));
        }
    }

    private void drainPokes() {
        int budget = SWEEP_BUDGET;
        Long key;
        while (budget-- > 0 && (key = pokes.poll()) != null) {
            drive(key);
        }
    }

    private void drive(long key) {
        ChunkMap map = this.chunkMap;
        if (map == null || inFlight.contains(key)) {
            return;
        }
        ChunkStatus target = demands.get(key);
        StaticCache2D<GenerationChunkHolder> cache = caches.get(key);
        // PEEK SEGURO: getVisibleChunkIfPresent es public y devuelve null si el chunk no tiene
        // holder. NUNCA usar acquireGeneration aca: revienta con NPE
        // (ChunkHolder.increaseGenerationRefCount sobre null) para chunks fuera del rango con
        // ticket, que es justo lo que toca el cierre del DAG. Medido: crash en "Exception
        // initializing level" en el primer debug run con demanda.
        // PEEK con stickiness (fix P6): holderCache -> cache de la task -> mapa de
        // ACTUALIZACION (no el visible: vanilla construye sus caches con acquireGeneration
        // sobre updatingChunkMap; el visible recorta los holders-border nivel 33+d que SI
        // existen y SI permiten el status del anillo d). Cacheando el exito.
        GenerationChunkHolder holder = holderCache.get(key);
        if (holder == null) {
            holder = cache != null
                    ? cache.get(ChunkPos.getX(key), ChunkPos.getZ(key))
                    : null;
            if (holder == null) {
                holder = map.getUpdatingChunkIfPresent(key);
            }
            if (holder != null) {
                holderCache.putIfAbsent(key, holder);
            }
        }
        if (holder == null || target == null) {
            if (holder == null) {
                // Demandado pero sin holder visible (fuera de ticket): jamas se podra generar
                // ahi — su estado en los anillos sigue EMPTY y bloquea a sus vecinos.
                sinHolder.increment();
            }
            return;
        }
        // persistedStatus==null = futures[EMPTY] sin completar = el step EMPTY NUNCA corrio.
        // En ese caso el primer step de la cadena es EMPTY MISMO: vanilla parte en
        // scheduleNextLayer con EMPTY y acquireStatusBump exige CAS (EMPTY -> structure_starts);
        // dispatchear structure_starts sobre un holder fresco revienta con
        // "Unexpected last startedWork status: null" (P6 2026-10-05; fue la fuente del
        // spam de 3GB: este catch se reintenta en cada sweep).
        ChunkStatus own = holder.getPersistedStatus();
        if (own != null && own.isOrAfter(target)) {
            // Target cumplido: si esta clave es centro de una task, liberar su claim
            // (espejo de ChunkGenerationTask.releaseClaim — fix P6).
            releaseFinishedClaims(key, holder);
            return;
        }
        List<ChunkStatus> all = ChunkStatus.getStatusList();
        int nextIndex = own == null ? 0 : own.getIndex() + 1;
        if (nextIndex >= all.size()) {
            return;
        }
        ChunkStatus next = all.get(nextIndex);
        if (cache == null) {
            // Radio del STEP, no el maximo global: el cache se usa para que el step lea a SUS
            // vecinos requeridos. Con el radio maximo (11) se creaba un cuadrado de 529 entradas
            // POR CHUNK DEMANDADO -> explosion de memoria en el cierre. Con el del step, un step
            // barato (STRUCTURE_STARTS no requiere vecinos) usa radio 0.
            int needRadius = ChunkStepGraph.maxDependencyRadius(next);
            cache = StaticCache2D.create(ChunkPos.getX(key), ChunkPos.getZ(key), needRadius,
                    (x, z) -> resolveHolder(ChunkPos.asLong(x, z)));
            // NO se persiste: persistir un cache por chunk demandado (el cierre toca cientos de
            // miles) era una explosion de memoria. Los que se persisten son los de los tasks,
            // que son pocos y son los que valen.
        }
        ChunkPos pos = holder.getPos();
        final StaticCache2D<GenerationChunkHolder> lookupCache = cache;
        ChunkStepGraph.NeighborLookup lookup = new ChunkStepGraph.NeighborLookup() {
            @Override
            public ChunkStatus statusAt(int x, int z) {
                GenerationChunkHolder h = lookupCache.get(x, z);
                return h == null ? null : h.getPersistedStatus();
            }

            @Override
            public ChunkStatus demandAt(int x, int z) {
                return demands.get(ChunkPos.asLong(x, z));
            }
        };
        if (!ChunkStepGraph.ready(next, pos.x, pos.z, lookup)) {
            blockedByDag.increment();
            if (++dagBlockSamples == 1 || (dagBlockSamples & 255) == 0) {
                lastDagBlock = next + ": " + ChunkStepGraph.readyDiag(next, pos.x, pos.z, lookup);
            }
            return;
        }
        if (!colorOrderSatisfied(next, pos.x, pos.z, lookup)) {
            blockedByColor.increment();
            if (++colorBlockSamples == 1 || (colorBlockSamples & 255) == 0) {
                lastColorBlock = colorDiag(next, pos.x, pos.z, lookup);
            }
            return;
        }
        // Gate de vanilla (fix P6): si el ticket del chunk no permite este status,
        // applyStep devuelve UNLOADED completado SIN ejecutar nada y SIN avanzar
        // persisted -> nuestro loop lo re-despachaba para siempre (medido: 2.19M
        // despachos de structure_starts para 6074 claves, pokes=46M en cola).
        if (holder.isStatusDisallowed(next)) {
            fueraDeRango.increment();
            // El target de la task es inalcanzable (next <= target): task muerta, liberar
            // su claim igual que la cancelacion de vanilla (fix P6).
            releaseFinishedClaims(key, holder);
            return;
        }
        inFlight.add(key);
        dispatched.increment();
        dispatchedByStatus[next.getIndex()].increment();
        final ChunkStatus step = next;
        final StaticCache2D<GenerationChunkHolder> stepCache = cache;
        try {
            holder.applyStep(ChunkStepGraph.generationStep(step), map, stepCache)
                    .whenComplete((result, error) -> {
                        inFlight.remove(key);
                        if (error != null) {
                            failed.increment();
                            logDispatchError("el future del step fallo", step, pos, error);
                            return;
                        }
                        if (result == null || !result.isSuccess()) {
                            // Resultado UNLOADED (ticket bajo/vanilla rechazo): NO avanzo
                            // nada y NO es progreso — contarlo como completado ocultaba el
                            // spin. Sin poke para no re-evaluar en caliente (fix P6).
                            rechazados.increment();
                            return;
                        }
                        completed.increment();
                        pokes.add(key);
                        for (int dx = -POKE_RADIUS; dx <= POKE_RADIUS; dx++) {
                            for (int dz = -POKE_RADIUS; dz <= POKE_RADIUS; dz++) {
                                pokes.add(ChunkPos.asLong(pos.x + dx, pos.z + dz));
                            }
                        }
                    });
        } catch (Throwable t) {
            inFlight.remove(key);
            failed.increment();
            logDispatchError("no se pudo despachar", step, pos, t);
        }
    }

    /**
     * Log con rate-limit. Sin esto, un dispatch invalido se reintenta por sweep y el
     * stacktrace por tick lleno 3GB de log en 3 minutos (medido, P6 2026-10-05).
     */
    private void logDispatchError(String context, ChunkStatus step, ChunkPos pos, Throwable t) {
        long n = errorCount.incrementAndGet();
        if (n <= 3 || n % 1000 == 0) {
            LOGGER.error("[Scheduler] {} {} en {} (error #{})", context, step, pos, n, t);
        } else {
            LOGGER.error("[Scheduler] {} {} en {} (error #{}; stacktrace suprimido por rate-limit)",
                    context, step, pos, n);
        }
    }

    /**
     * Orden de color para los steps que escriben a vecinos (ver scheduler-design.md P3).
     *
     * <p>Fix P6: solo se espera a vecinos que EL SCHEDULER LLEGARA a despachar en este mismo
     * status (demanda >= status). Un vecino cuya demanda maxima es menor NUNCA ejecutara
     * este step, asi que no puede haber carrera con el — exigirle el status era un deadlock
     * garantizado (medido: 2.1M bloqueos esperando FEATURES a vecinos demandados a BIOMES).</p>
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
                    ChunkStatus dmd = lookup.demandAt(cx + dx, cz + dz);
                    if (dmd != null && dmd.isOrAfter(status)) {
                        return false; // lo alcanzara: hay que esperar a que complete
                    }
                    // jamas despachara este step en ese vecino: sin carrera posible.
                }
            }
        }
        return true;
    }

    /** Diagnostico del gate de color (P6): replica {@link #colorOrderSatisfied} reportando el
     *  primer vecino fallido. Se invoca solo al muestrear el bloqueo. */
    private String colorDiag(ChunkStatus status, int cx, int cz,
                             ChunkStepGraph.NeighborLookup lookup) {
        int writeRadius = ChunkStepGraph.writeRadius(status);
        if (writeRadius <= 0) {
            return null;
        }
        int conflictRadius = 2 * writeRadius;
        int myColor = ChunkStepGraph.colorOf(cx, cz, writeRadius);
        for (int dx = -conflictRadius; dx <= conflictRadius; dx++) {
            for (int dz = -conflictRadius; dz <= conflictRadius; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                int theirColor = ChunkStepGraph.colorOf(cx + dx, cz + dz, writeRadius);
                if (theirColor >= myColor) {
                    continue;
                }
                ChunkStatus theirs = lookup.statusAt(cx + dx, cz + dz);
                if (theirs == null || theirs.isBefore(status)) {
                    ChunkStatus dmd = lookup.demandAt(cx + dx, cz + dz);
                    if (dmd != null && dmd.isOrAfter(status)) {
                        return "status=" + status + " miColor=" + myColor
                                + " vecino=(" + (cx + dx) + "," + (cz + dz) + ") color=" + theirColor
                                + " estado=" + (theirs == null ? "SIN-HOLDER" : theirs.toString())
                                + " demanda=" + dmd + " (espera legitima)";
                    }
                    // demanda menor: este vecino jamas ejecutara `status` — sin carrera.
                }
            }
        }
        return null;
    }

    /**
     * Resolucion de holder para vecinos con stickiness (fix P6): cache -> mapa de
     * ACTUALIZACION -> cacheando el exito. El mapa visible recorta los holders-border
     * (nivel 33+d alrededor de cada ticket) que SI existen en updatingChunkMap: con
     * getVisibleChunkIfPresent se leian como SIN-HOLDER y el pregen se trababa en la
     * ventana (medido: stall 3350/4225, sinHolder=135832).
     */
    private GenerationChunkHolder resolveHolder(long key) {
        GenerationChunkHolder h = holderCache.get(key);
        if (h == null && this.chunkMap != null) {
            h = this.chunkMap.getUpdatingChunkIfPresent(key);
            if (h != null) {
                holderCache.putIfAbsent(key, h);
            }
        }
        return h;
    }

    /**
     * Libera los claims de las tasks cuyo target ya se cumplio o quedo inalcanzable — el
     * espejo exacto de {@code ChunkGenerationTask.releaseClaim()} (fix P6 2026-10-05).
     *
     * <p>Nunca ejecutamos la task vanilla, asi que sin esto {@code generationRefCount} queda
     * >0 para siempre en el radio-11 de cada task y {@code ChunkMap.processUnloads} hace
     * {@code if (refcount != 0) continue} sin drenar nunca {@code toDrop}: el shutdown se
     * colgaba girando en el stopServer (medido con jstack: Server thread RUNNABLE en
     * processUnloads durante Saving worlds).</p>
     */
    private void releaseFinishedClaims(long key, GenerationChunkHolder holder) {
        List<Claimed> list = claims.get(key);
        if (list == null) {
            return;
        }
        ChunkStatus persisted = holder.getPersistedStatus();
        java.util.Iterator<Claimed> it = list.iterator();
        while (it.hasNext()) {
            Claimed claimed = it.next();
            ChunkStatus target = claimed.task().targetStatus;
            boolean reached = persisted != null && persisted.isOrAfter(target);
            boolean dead = holder.isStatusDisallowed(target);
            if (reached || dead) {
                StaticCache2D<GenerationChunkHolder> cache = claimed.cache();
                if (cache != null && this.chunkMap != null) {
                    cache.forEach(this.chunkMap::releaseGeneration);
                }
                it.remove();
            }
        }
        if (list.isEmpty()) {
            claims.remove(key, list);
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
        // Histograma por status: d=m despachados / m=demanda maxima pedida en ese status.
        StringBuilder hist = new StringBuilder();
        java.util.List<ChunkStatus> all = ChunkStatus.getStatusList();
        long[] dem = new long[all.size()];
        for (ChunkStatus s : demands.values()) {
            dem[s.getIndex()]++;
        }
        for (int i = 0; i < all.size(); i++) {
            long d = dispatchedByStatus[i].sum();
            if (d > 0 || dem[i] > 0) {
                if (hist.length() > 0) {
                    hist.append(' ');
                }
                hist.append(all.get(i).getName()).append(":d").append(d).append("/m").append(dem[i]);
            }
        }
        return String.format(java.util.Locale.ROOT,
                "[Scheduler] despachados=%d completados=%d fallidos=%d enVuelo=%d "
                        + "bloqueadosDag=%d bloqueadosColor=%d demanda=%d cierre=%d pokes=%d "
                        + "sinHolder=%d fueraDeRango=%d rechazados=%d claims=%d hist=[%s] blkDag=[%s] blkColor=[%s]",
                dispatched.sum(), completed.sum(), failed.sum(), inFlight.size(),
                blockedByDag.sum(), blockedByColor.sum(), demands.size(),
                closuresAdded.sum(), pokes.size(), sinHolder.sum(),
                fueraDeRango.sum(), rechazados.sum(), claims.size(),
                hist, lastDagBlock, lastColorBlock);
    }
}
