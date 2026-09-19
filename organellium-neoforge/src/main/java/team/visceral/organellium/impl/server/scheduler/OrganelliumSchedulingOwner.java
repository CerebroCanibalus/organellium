// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2c/2d
//
// ADR 0006 paso 1.2c/2d — DUENO del driving loop de generacion.
//
// 1.2c: reemplaza el `worldgenMailbox` de vanilla (UN hilo) por un pool.
// 2d:   PRIORIDAD por `ticketLevel` del holder (menor = mas cerca del player =
//       primero). Mecanismo inspirado en el `SchedulingManager` de C2ME
//       (`min(ChunkLevel, currentSyncLoad)`); por ahora usamos ticketLevel
//       (barato y directo). El priority queue solo ordena lo ENCOLADO; si hay
//       hilos libres, la tarea corre ya.
//
// SEGURIDAD: la da `ChunkAreaLock` — cada `holder.applyStep` se envuelve con
// locks del area (2*blockStateWriteRadius+1)^2 (mecanismo C2ME).

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.cytoplasm.scheduler.lock.ChunkAreaLock;

import java.util.Comparator;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ADR 0006 paso 1.2c/2d — dueno del scheduling de generacion con prioridad.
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

    /**
     * ADR 0006 paso 2d-refine — chunk que el server thread esta esperando
     * SINCronicamente (mecanismo C2ME `SchedulingManager.currentSyncLoad`).
     * Sus vecinos (Chebyshev <= 8) suben de prioridad -> destraba el server thread.
     * Escrito/leido en el server thread; volatile por si el pool lo lee.
     */
    private volatile net.minecraft.world.level.ChunkPos currentSyncLoad = null;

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
        LOGGER.info("[1.2c/2d] scheduling owner listo ({} hilos, area-locks ON, prioridad=ticketLevel)", threads);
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
        int priority = priorityOf(task);
        pool.execute(new PrioritizedTask(priority, seq.getAndIncrement(), () -> runTask(task)));
    }

    /**
     * Prioridad = min(ticketLevel, distancia al currentSyncLoad si <= 8).
     * Menor = mas urgente. Mismo criterio que el `SchedulingManager` de C2ME.
     */
    private int priorityOf(ChunkGenerationTask task) {
        int priority = task.getCenter().getTicketLevel();
        net.minecraft.world.level.ChunkPos sync = this.currentSyncLoad;
        if (sync != null) {
            net.minecraft.world.level.ChunkPos pos = task.getCenter().getPos();
            int distance = Math.max(Math.abs(pos.x - sync.x), Math.abs(pos.z - sync.z));
            if (distance <= 8) {
                priority = Math.min(priority, distance);
            }
        }
        return priority;
    }

    /** Marca el chunk que el server thread espera sincronicamente (server thread). */
    public void setCurrentSyncLoad(int x, int z) {
        this.currentSyncLoad = new net.minecraft.world.level.ChunkPos(x, z);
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

    public int queueDepth() {
        return pool.getQueue().size();
    }

    public String report() {
        return "schedOwner_submitted=" + submitted() + " | failed=" + failed()
                + " | queued=" + queueDepth();
    }

    /** Runnable comparable: prioridad ascendente, empate por orden de llegada. */
    private static final class PrioritizedTask implements Runnable, Comparable<PrioritizedTask> {
        private final int priority;
        private final long seq;
        private final Runnable delegate;

        PrioritizedTask(int priority, long seq, Runnable delegate) {
            this.priority = priority;
            this.seq = seq;
            this.delegate = delegate;
        }

        @Override
        public int compareTo(PrioritizedTask other) {
            int byPriority = Integer.compare(priority, other.priority);
            return byPriority != 0 ? byPriority : Long.compare(seq, other.seq);
        }

        @Override
        public void run() {
            delegate.run();
        }
    }
}
