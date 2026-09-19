// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2c
//
// ADR 0006 paso 1.2c — DUENO del driving loop de generacion. Reemplaza el
// `worldgenMailbox` de vanilla (UN hilo) por un pool multi-hilo.
//
// SEGURIDAD: la da `ChunkAreaLock` — cada `holder.applyStep` se envuelve con
// locks del area (2*blockStateWriteRadius+1)^2. SURFACE/CARVERS/NOISE radius 0
// -> paralelismo total; FEATURES radius 1 -> vecinos solapados serializan.
// Mecanismo tomado de C2ME (runTaskWithLockRadius).

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.cytoplasm.scheduler.lock.ChunkAreaLock;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ADR 0006 paso 1.2c — dueno del scheduling de generacion.
 */
public final class OrganelliumSchedulingOwner {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/SchedulingOwner");
    private static final OrganelliumSchedulingOwner INSTANCE = new OrganelliumSchedulingOwner();

    private final ExecutorService pool;
    /** Lock global de areas (compartido por todas las dimensiones). */
    private final ChunkAreaLock areaLock = new ChunkAreaLock();

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();

    private OrganelliumSchedulingOwner() {
        int cores = Runtime.getRuntime().availableProcessors();
        int threads = Math.max(2, Math.min(8, cores - 2));
        AtomicInteger idx = new AtomicInteger();
        ThreadFactory factory = r -> {
            Thread t = new Thread(r, "organellium-sched-" + idx.incrementAndGet());
            t.setDaemon(true);
            return t;
        };
        this.pool = Executors.newFixedThreadPool(threads, factory);
        LOGGER.info("[1.2c] scheduling owner listo ({} hilos, area-locks ON)", threads);
    }

    public static OrganelliumSchedulingOwner getInstance() {
        return INSTANCE;
    }

    public ChunkAreaLock areaLock() {
        return areaLock;
    }

    /**
     * Corre el task y re-encola al completar cada capa — mismo contrato que el
     * `runGenerationTask` de vanilla, pero en nuestro pool (no el mailbox).
     */
    public void submit(ChunkGenerationTask task) {
        submitted.incrementAndGet();
        pool.execute(() -> {
            try {
                CompletableFuture<?> future = task.runUntilWait();
                if (future != null) {
                    future.thenRun(() -> submit(task));
                }
            } catch (Throwable t) {
                failed.incrementAndGet();
                LOGGER.warn("[1.2c] task de generacion fallo", t);
            }
        });
    }

    public long submitted() {
        return submitted.get();
    }

    public long failed() {
        return failed.get();
    }

    public String report() {
        return "schedOwner_submitted=" + submitted() + " | failed=" + failed();
    }
}
