// [DELTA] Organellium (2026-09-18/19) - Module: neoforge - ADR 0006 paso 1.2c/2d + SAFE_PHASES + 2d-prefetch-v2
//
// ADR 0006 paso 1.2c/2d — DUENO del driving loop de generacion (SAFE phases).
//
// 1.2c: reemplaza el `worldgenMailbox` de vanilla (UN hilo) por un pool, SOLO
//       para SAFE phases (target < FEATURES). Las fases FEATURES/LIGHT/SPAWN
//       siguen yendo al vanilla mailbox via `runGenerationTask` (mixin).
// 2d:   PRIORIDAD por `ticketLevel` + boost por `currentSyncLoad`.
// 2d-prefetch-v2 (2026-09-19): patron "cancelar task viejo" con UN SOLO
//       `AtomicBoolean claimed`. Quien gana el `compareAndSet(false,true)`
//       es dueno; los demas (worker race, boost race, dedup race) ven `true`
//       y salen. Sin esto, el doble-release del `ChunkAreaLock` corrompe el
//       lock y la generacion se cae (medido: -93.5% throughput en v1).
//       Cleanup del `queuedByPos` en `finally` del ganador para evitar leak
//       y GC pressure (medido: -69.8% sin cleanup vs +8-15% con cleanup).
//
// SAFE_PHASES (2026-09-19): el pool corre SOLO target < FEATURES. Las fases
// UNSAFE (FEATURES+) van al vanilla mailbox single-thread. Esto evita el
// deadlock clasico: un worker del pool espera un future que solo el server
// thread completa, pero el server thread esta en `managedBlock` esperando
// que el worker termine.
//
// SEGURIDAD: la da `ChunkAreaLock` — cada `holder.applyStep` se envuelve con
// locks del area (2*blockStateWriteRadius+1)^2 (mecanismo C2ME).

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.cytoplasm.scheduler.lock.ChunkAreaLock;

import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ADR 0006 paso 1.2c/2d + SAFE_PHASES + 2d-prefetch-v2 — dueno del scheduling
 * de generacion SOLO para SAFE phases (target anterior a FEATURES).
 */
public final class OrganelliumSchedulingOwner {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/SchedulingOwner");
    private static final OrganelliumSchedulingOwner INSTANCE = new OrganelliumSchedulingOwner();

    private final ThreadPoolExecutor pool;
    /** Lock global de areas (compartido por todas las dimensiones). */
    private final ChunkAreaLock areaLock = new ChunkAreaLock();

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong seq = new AtomicLong();
    private final AtomicLong prefetchBoosts = new AtomicLong();

    /**
     * Chunk que el server thread esta esperando sincronicamente. Sus vecinos
     * (radio 1) reciben boost de prioridad.
     */
    private volatile ChunkPos currentSyncLoad = null;

    /**
     * Mapa de idempotencia/boost. Indexa por `ChunkPos.toLong()`. Contiene
     * solo tasks encolados (NO ejecutados). El boost/dedup mira este mapa.
     */
    private final ConcurrentMap<Long, PrioritizedTask> queuedByPos = new ConcurrentHashMap<>();

    private OrganelliumSchedulingOwner() {
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(2, Math.min(8, cores - 2));
        AtomicInteger idx = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "organellium-sched-" + idx.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        Comparator<Runnable> byPriority = (a, b) ->
                ((PrioritizedTask) a).compareTo((PrioritizedTask) b);
        this.pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(11, byPriority), factory);
        LOGGER.info("[1.2c/2d] scheduling owner listo ({} hilos, SAFE_PHASES routing, prioridad=ticket+syncLoad, boost=prefetch con claimed-atomicidad)", threads);
    }

    public static OrganelliumSchedulingOwner getInstance() {
        return INSTANCE;
    }

    public ChunkAreaLock areaLock() {
        return areaLock;
    }

    /**
     * Encola el task (solo SAFE phases pasan por aqui, filtrado en el mixin).
     * Prioridad por ticketLevel + boost por currentSyncLoad. Deduplicacion por
     * `queuedByPos`: si ya hay un task encolado para este pos, intenta cancelarlo
     * (claimed-atomicidad). Si ya empezo, no hace nada.
     */
    public void submit(ChunkGenerationTask task) {
        submitted.incrementAndGet();
        long posKey = task.getCenter().getPos().toLong();
        PrioritizedTask pt = new PrioritizedTask(priorityOf(task), seq.getAndIncrement(), posKey, queuedByPos, () -> runTask(task));
        PrioritizedTask prev = queuedByPos.put(posKey, pt);
        if (prev != null) {
            prev.tryClaim();
        }
        pool.execute(pt);
    }

    /**
     * Prioridad = min(ticketLevel, distancia al currentSyncLoad si <= 8).
     */
    private int priorityOf(ChunkGenerationTask task) {
        int priority = task.getCenter().getTicketLevel();
        ChunkPos sync = this.currentSyncLoad;
        if (sync != null) {
            ChunkPos pos = task.getCenter().getPos();
            int distance = Math.max(Math.abs(pos.x - sync.x), Math.abs(pos.z - sync.z));
            if (distance <= 8) {
                priority = Math.min(priority, distance);
            }
        }
        return priority;
    }

    /**
     * Marca el chunk que el server thread espera sincronicamente (server thread).
     * Ademas: boost de prioridad (priority=0) a los 8 vecinos radio 1 que ya
     * estan encolados. Claimed-atomicidad garantiza que un task en ejecucion
     * NO se reemplaza.
     */
    public void setCurrentSyncLoad(int x, int z) {
        this.currentSyncLoad = new ChunkPos(x, z);
        boostNeighbors(x, z);
    }

    private void boostNeighbors(int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue;
                long key = ChunkPos.asLong(cx + dx, cz + dz);
                PrioritizedTask existing = queuedByPos.get(key);
                if (existing == null) continue;
                if (!existing.tryClaim()) continue;
                PrioritizedTask boosted = new PrioritizedTask(0, seq.getAndIncrement(), key, queuedByPos, existing.delegate());
                queuedByPos.put(key, boosted);
                pool.execute(boosted);
                prefetchBoosts.incrementAndGet();
            }
        }
    }

    public void clearCurrentSyncLoad() {
        this.currentSyncLoad = null;
    }

    private void runTask(ChunkGenerationTask task) {
        try {
            CompletableFuture<?> future = task.runUntilWait();
            if (future != null) {
                future.thenRun(() -> submit(task));
            }
        } catch (Throwable t) {
            failed.incrementAndGet();
            LOGGER.warn("[1.2c] task de generacion fallo", t);
        }
    }

    public long submitted() {
        return submitted.get();
    }

    public long failed() {
        return failed.get();
    }

    public long prefetchBoosts() {
        return prefetchBoosts.get();
    }

    public int queueDepth() {
        return pool.getQueue().size();
    }

    public String report() {
        return "schedOwner_submitted=" + submitted() + " | failed=" + failed()
                + " | queued=" + queueDepth() + " | prefetchBoosts=" + prefetchBoosts();
    }

    /**
     * Runnable comparable con atomicidad via `claimed` unico. Cleanup del
     * `queuedByPos` en `finally` del ganador para evitar leak y GC pressure.
     */
    private static final class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        private final int priority;
        private final long seq;
        private final long posKey;
        private final ConcurrentMap<Long, PrioritizedTask> index;
        private final Runnable delegate;
        private final AtomicBoolean claimed = new AtomicBoolean(false);

        PrioritizedTask(int priority, long seq, long posKey,
                        ConcurrentMap<Long, PrioritizedTask> index, Runnable delegate) {
            this.priority = priority;
            this.seq = seq;
            this.posKey = posKey;
            this.index = index;
            this.delegate = delegate;
        }

        boolean tryClaim() {
            return claimed.compareAndSet(false, true);
        }

        Runnable delegate() {
            return delegate;
        }

        @Override
        public int compareTo(PrioritizedTask other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
        }

        @Override
        public void run() {
            if (!claimed.compareAndSet(false, true)) {
                return;
            }
            try {
                delegate.run();
            } finally {
                index.remove(posKey, this);
            }
        }
    }
}
