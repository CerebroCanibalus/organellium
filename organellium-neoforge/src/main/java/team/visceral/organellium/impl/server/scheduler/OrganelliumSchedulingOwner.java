// [DELTA] Organellium (2026-09-18/19) - Module: neoforge - ADR 0006 paso 1.2c/2d + 2d-prefetch
//
// ADR 0006 paso 1.2c/2d — DUENO del driving loop de generacion.
//
// 1.2c: reemplaza el `worldgenMailbox` de vanilla (UN hilo) por un pool.
// 2d:   PRIORIDAD por `ticketLevel` del holder (menor = mas cerca del player =
//       primero). Mecanismo inspirado en el `SchedulingManager` de C2ME
//       (`min(ChunkLevel, currentSyncLoad)`); usamos `ticketLevel` +
//       `currentSyncLoad` (barato y directo). El priority queue solo ordena lo
//       ENCOLADO; si hay hilos libres, la tarea corre ya.
// 2d-prefetch (2026-09-19): cuando el server thread marca `currentSyncLoad=(x,z)`,
//       BOOST de prioridad a los 8 vecinos radio 1 que ya estan encolados
//       (cancelamos el viejo PrioritizedTask y encolamos uno nuevo con priority=0).
//       Ataca el `e2e p99` (lag spikes al teleportar): el server entra al
//       managedBlock y los vecinos ya estan corriendo/generados.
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
 * ADR 0006 paso 1.2c/2d/2d-prefetch — dueno del scheduling de generacion
 * con prioridad por ticket + boost por sync-load (radio 1).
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
     * SINCronicamente (mecanismo C2ME `SchedulingManager.currentSyncLoad`).
     * Sus vecinos (Chebyshev <= 8) suben de prioridad -> destraba el server thread.
     * Escrito/leido en el server thread; volatile por si el pool lo lee.
     */
    private volatile ChunkPos currentSyncLoad = null;

    /**
     * ADR 0006 paso 2d-prefetch (2026-09-19) — mapa de idempotencia/boost.
     * Indexa por `ChunkPos.asLong`. Contiene SOLO tasks encolados o running
     * (no completados). El boost mira este mapa para reencolar con prioridad 0.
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
        // PriorityBlockingQueue ordena lo encolado por PrioritizedTask.compareTo.
        // Comparator explicito: Runnable NO es Comparable, asi que no vale naturalOrder().
        Comparator<Runnable> byPriority = (a, b) ->
                ((PrioritizedTask) a).compareTo((PrioritizedTask) b);
        this.pool = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new PriorityBlockingQueue<>(11, byPriority), factory);
        LOGGER.info("[1.2c/2d] scheduling owner listo ({} hilos, area-locks ON, prioridad=ticket+syncLoad, boost=prefetch)", threads);
    }

    public static OrganelliumSchedulingOwner getInstance() {
        return INSTANCE;
    }

    public ChunkAreaLock areaLock() {
        return areaLock;
    }

    /**
     * Encola el task con prioridad = ticketLevel del holder (menor = mas cerca
     * del player = primero). Re-encola al completar cada capa.
     */
    public void submit(ChunkGenerationTask task) {
        submitted.incrementAndGet();
        long posKey = task.getCenter().getPos().toLong();
        PrioritizedTask pt = new PrioritizedTask(priorityOf(task), seq.getAndIncrement(), posKey, queuedByPos, () -> runTask(task));
        // Deduplicacion: si ya hay un task encolado/running para este pos, lo cancelamos.
        // (puede pasar si vanilla + nuestro codigo se solapan; el segundo submit gana).
        PrioritizedTask prev = queuedByPos.put(posKey, pt);
        if (prev != null) {
            prev.cancel();
        }
        pool.execute(pt);
    }

    /**
     * Prioridad = min(ticketLevel, distancia al currentSyncLoad si <= 8).
     * Menor = mas urgente. Mismo criterio que el `SchedulingManager` de C2ME.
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
     * ADEMAS: boost de prioridad (priority=0) a los 8 vecinos radio 1 que ya
     * estan encolados. Esto ataca `e2e p99` (lag spikes al teleportar) — el
     * server entra al managedBlock y los vecinos ya estan corriendo/generados.
     */
    public void setCurrentSyncLoad(int x, int z) {
        this.currentSyncLoad = new ChunkPos(x, z);
        boostNeighbors(x, z);
    }

    /**
     * Boost de prioridad para los 8 vecinos radio 1 que ya estan encolados.
     * Idempotente y conservador: si el vecino NO esta encolado, no hace nada
     * (vanilla lo encolara despues y el `priorityOf` ya le dara prioridad alta
     * porque `currentSyncLoad` esta activo). Si esta encolado, lo reencolamos
     * con prioridad 0 cancelando el viejo.
     */
    private void boostNeighbors(int cx, int cz) {
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                if (dx == 0 && dz == 0) continue; // el centro ya es currentSyncLoad
                long key = ChunkPos.asLong(cx + dx, cz + dz);
                PrioritizedTask existing = queuedByPos.get(key);
                if (existing == null || existing.isCancelled()) continue;
                // Creamos un nuevo PrioritizedTask con prioridad 0 (maxima).
                // Reusamos el Runnable original — `runTask(task)` es idempotente
                // en cuanto a que si la fase ya avanzo, `runUntilWait` retorna rapido.
                PrioritizedTask boosted = new PrioritizedTask(0, seq.getAndIncrement(), key, queuedByPos, existing.delegate());
                PrioritizedTask prev = queuedByPos.put(key, boosted);
                if (prev == existing) {
                    existing.cancel();
                    pool.execute(boosted);
                    prefetchBoosts.incrementAndGet();
                } else if (prev != null) {
                    // Otro task se metio entre medio; cancelamos el nosso y dejamos el otro.
                    boosted.cancel();
                }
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
     * Runnable comparable: prioridad ascendente, empate por orden de llegada.
     * Tiene `cancelled` para que el boost pueda "matar" un viejo task encolado
     * (chequeo en `run()`). Tambien expone `delegate()` para que el boost pueda
     * reenvolver el mismo Runnable en un nuevo PrioritizedTask. Al ejecutar, se
     * elimina del mapa de idempotencia (best-effort: si ya fue reemplazado,
     * `remove(key, value)` no hace nada).
     */
    private static final class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        private final int priority;
        private final long seq;
        private final long posKey;
        private final ConcurrentMap<Long, PrioritizedTask> index;
        private final Runnable delegate;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);

        PrioritizedTask(int priority, long seq, long posKey,
                        ConcurrentMap<Long, PrioritizedTask> index, Runnable delegate) {
            this.priority = priority;
            this.seq = seq;
            this.posKey = posKey;
            this.index = index;
            this.delegate = delegate;
        }

        long posKey() {
            return posKey;
        }

        Runnable delegate() {
            return delegate;
        }

        boolean cancel() {
            return cancelled.compareAndSet(false, true);
        }

        boolean isCancelled() {
            return cancelled.get();
        }

        @Override
        public int compareTo(PrioritizedTask other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
        }

        @Override
        public void run() {
            if (cancelled.get()) {
                // Fuimos boosteados/reemplazados; no hacemos nada.
                return;
            }
            try {
                delegate.run();
            } finally {
                // Best-effort: si el boost nos puso un nuevo task en el index,
                // `remove(key, this)` no hace nada (no somos el "current").
                index.remove(posKey, this);
            }
        }
    }
}
