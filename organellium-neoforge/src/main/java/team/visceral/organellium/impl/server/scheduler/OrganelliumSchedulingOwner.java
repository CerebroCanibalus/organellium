// [DELTA] Organellium (2026-09-18/19) - Module: neoforge - ADR 0006 paso 1.2c/2d + 2d-prefetch-v2
//
// ADR 0006 paso 1.2c/2d — DUENO del driving loop de generacion.
//
// 1.2c: reemplaza el `worldgenMailbox` de vanilla (UN hilo) por un pool.
// 2d:   PRIORIDAD por `ticketLevel` del holder + boost por `currentSyncLoad`.
// 2d-prefetch-v2 (2026-09-19): el patron "cancelar task viejo" requiere atomicidad.
//       La v1 usaba `cancelled` flag separado -> race con worker que ya empezo.
//       La v2 usa UN SOLO `AtomicBoolean claimed` que combina start+cancel:
//         - quien hace `compareAndSet(false,true)` primero gana
//         - el worker: `if (!tryClaim()) return;` antes de delegate.run()
//         - el boost/dedup: `if (existing.tryClaim()) { reencolar con priority 0 }`
//         Si el worker YA claimed, el boost/dedup ve true y deja correr.
//         Si el boost claimed primero, el worker ve true y sale sin tocar nada.
//       Resultado: cero doble-release del area lock, cero doble-ejecucion.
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
 * ADR 0006 paso 1.2c/2d/2d-prefetch-v2 — dueno del scheduling con prioridad y
 * boost por sync-load usando claimed-atomicidad.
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
     * ADR 0006 paso 2d-refine — chunk que el server thread esta esperando
     * SINCronicamente. Sus vecinos (radio 1) reciben boost de prioridad.
     */
    private volatile ChunkPos currentSyncLoad = null;

    /**
     * Mapa de idempotencia/boost — indexa por `ChunkPos.toLong()`. Contiene
     * solo tasks encolados (NO ejecutados). El boost mira este mapa para
     * reencolar con prioridad 0; el dedup para cancelar duplicados.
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
        LOGGER.info("[1.2c/2d-v2] scheduling owner listo ({} hilos, area-locks ON, prioridad=ticket+syncLoad, boost=prefetch con claimed-atomicidad)", threads);
    }

    public static OrganelliumSchedulingOwner getInstance() {
        return INSTANCE;
    }

    public ChunkAreaLock areaLock() {
        return areaLock;
    }

    /**
     * Encola el task con prioridad por ticketLevel + boost por currentSyncLoad.
     * Deduplicacion por `queuedByPos`: si ya hay un task encolado/running para
     * este pos, intenta cancelarlo (claimed-atomicidad). Si ya empezo, no hace
     * nada — el nuevo ira despues.
     */
    public void submit(ChunkGenerationTask task) {
        submitted.incrementAndGet();
        long posKey = task.getCenter().getPos().toLong();
        PrioritizedTask pt = new PrioritizedTask(priorityOf(task), seq.getAndIncrement(), posKey, () -> runTask(task));
        PrioritizedTask prev = queuedByPos.put(posKey, pt);
        if (prev != null) {
            // Si el viejo ya claimed (esta ejecutando), no podemos reemplazarlo.
            // El nuevo pt queda en la cola y se ejecutara despues. El viejo termina
            // su fase actual normalmente y luego submit() lo reencola via thenRun.
            // Si el viejo NO claimed aun (esta solo encolado), lo reclamamos: el
            // worker que lo saque vera claimed=true y saldra sin ejecutar.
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
     * NO se reemplaza (el boost intenta tryClaim y falla si ya empezo).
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
                // claimed-atomicidad: si ya empezo a ejecutar, tryClaim devuelve
                // false y dejamos correr. Si solo esta encolado, lo reclamamos y
                // reencolamos con prioridad 0.
                if (!existing.tryClaim()) continue;
                Runnable originalDelegate = existing.delegate;
                PrioritizedTask boosted = new PrioritizedTask(0, seq.getAndIncrement(), key, originalDelegate);
                queuedByPos.put(key, boosted);
                pool.execute(boosted);
                prefetchBoosts.incrementAndGet();
            }
        }
    }

    /** Limpia el sync-load (server thread). */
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
     * Runnable comparable. La atomicidad la da `claimed`: quien gana el
     * `compareAndSet(false,true)` se queda con el derecho a ejecutar. Los demas
     * (worker race, boost race, dedup race) ven `true` y salen sin tocar nada.
     * Patron inspirado en "compare-and-set ownership" para resolver el bug de
     * la v1 (doble-release del area lock).
     */
    private static final class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        private final int priority;
        private final long seq;
        private final long posKey;
        private final Runnable delegate;
        private final AtomicBoolean claimed = new AtomicBoolean(false);

        PrioritizedTask(int priority, long seq, long posKey, Runnable delegate) {
            this.priority = priority;
            this.seq = seq;
            this.posKey = posKey;
            this.delegate = delegate;
        }

        /**
         * Intenta reclamar este task. Devuelve true si NADIE lo ha reclamado
         * aun (y por lo tanto este caller es el dueno legitimo). Devuelve
         * false si ya fue reclamado por otro (worker, boost o dedup).
         */
        boolean tryClaim() {
            return claimed.compareAndSet(false, true);
        }

        @Override
        public int compareTo(PrioritizedTask other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
        }

        @Override
        public void run() {
            // claimed-atomicidad: si ya fue reclamado (por un boost/dedup que
            // nos gano la carrera, o por otro worker), salimos sin ejecutar.
            // Si NADIE lo reclamo aun, lo reclamamos nosotros y ejecutamos.
            if (!claimed.compareAndSet(false, true)) {
                return;
            }
            delegate.run();
        }
    }
}
