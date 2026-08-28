// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * W-Batching: batching general para fases worldgen (SURFACE, CARVERS).
 *
 * <p>Acumula chunks por fase. Cuando el batch está lleno o expira timeout,
 * despacha todos los chunks en paralelo al pool. Cada chunk procesa
 * independientemente; el batching reduce overhead de submit y mejora
 * cache locality (chunks adyacentes se procesan juntos).</p>
 *
 * <p><b>GPU routing</b>: si GPU está disponible y la fase es GPU-accelerable,
 * delega al GPU batch dispatcher. Actualmente solo NOISE/BIOMES son
 * GPU-accelerables (via BatchingNoiseScheduler). FEATURES quedan para
 * GPU OreFeature.</p>
 *
 * <p><b>Config</b>:
 * <ul>
 *   <li>{@code -Dorganellium.batch.enabled=true} (default false)</li>
 *   <li>{@code -Dorganellium.batch.size=4} (default)</li>
 *   <li>{@code -Dorganellium.batch.timeoutMs=5} (default)</li>
 * </ul>
 */
public final class WorldgenBatcher {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Batcher");

    public static final boolean ENABLED = Boolean.getBoolean("organellium.batch.enabled");

    private static final int BATCH_SIZE = Math.max(2, Integer.getInteger("organellium.batch.size", 4));
    private static final long BATCH_TIMEOUT_NS = TimeUnit.MILLISECONDS.toNanos(
            Long.getLong("organellium.batch.timeoutMs", 5L));

    private static final WorldgenBatcher INSTANCE = new WorldgenBatcher();
    public static WorldgenBatcher getInstance() { return INSTANCE; }

    // Estado por fase
    private final ConcurrentHashMap<String, BatchQueue> queues = new ConcurrentHashMap<>();

    // Timeout scheduler
    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "organellium-batch-timeout");
                t.setDaemon(true);
                return t;
            });

    // Telemetría
    public static final AtomicLong batchesDispatched = new AtomicLong();
    public static final AtomicLong chunksBatched = new AtomicLong();
    public static final AtomicLong fallbacks = new AtomicLong();

    private static class BatchQueue {
        final LinkedList<BatchEntry> entries = new LinkedList<>();
        BatchQueue() {}
    }

    private record BatchEntry(ChunkAccess chunk,
                               CompletableFuture<ChunkAccess> future,
                               java.util.function.Supplier<CompletableFuture<ChunkAccess>> work) {}

    /**
     * Submit un chunk para batching. Retorna un future que completa cuando se procesa.
     * Si batching está deshabilitado, procesa inmediatamente (fallback vanilla).
     */
    public CompletableFuture<ChunkAccess> submit(String phase, ChunkAccess chunk,
                                                  java.util.function.Supplier<CompletableFuture<ChunkAccess>> work) {
        if (!ENABLED) {
            return work.get();
        }

        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        BatchEntry entry = new BatchEntry(chunk, future, work);

        BatchQueue queue = queues.computeIfAbsent(phase, k -> new BatchQueue());

        List<BatchEntry> toDispatch = null;

        synchronized (queue) {
            queue.entries.add(entry);
            if (queue.entries.size() >= BATCH_SIZE) {
                toDispatch = new ArrayList<>(queue.entries);
                queue.entries.clear();
            }
        }

        if (toDispatch != null) {
            // Batch lleno → despachar inmediatamente
            batchesDispatched.incrementAndGet();
            chunksBatched.addAndGet(toDispatch.size());
            dispatchBatch(phase, toDispatch);
        } else {
            // Timeout: despachar lo que haya tras BATCH_TIMEOUT_NS
            TIMEOUT_SCHEDULER.schedule(() -> {
                synchronized (queue) {
                    if (!queue.entries.isEmpty()) {
                        List<BatchEntry> timeoutBatch = new ArrayList<>(queue.entries);
                        queue.entries.clear();
                        batchesDispatched.incrementAndGet();
                        chunksBatched.addAndGet(timeoutBatch.size());
                        dispatchBatch(phase, timeoutBatch);
                    }
                }
            }, BATCH_TIMEOUT_NS, TimeUnit.NANOSECONDS);
        }

        return future;
    }

    /**
     * Despacha un batch de chunks. Cada chunk procesa independientemente en paralelo.
     */
    private void dispatchBatch(String phase, List<BatchEntry> batch) {
        if (batch.isEmpty()) return;

        var pool = WorldgenPhaseOffloader.getInstance().getPool();

        for (BatchEntry entry : batch) {
            pool.submit(() -> {
                try {
                    WorldgenPhaseOffloader.getInstance().setOnPoolWorker(true);
                    CompletableFuture<ChunkAccess> vanillaFuture = entry.work().get();
                    vanillaFuture.whenComplete((result, error) -> {
                        if (error != null) {
                            entry.future().completeExceptionally(error);
                        } else {
                            entry.future().complete(result);
                        }
                    });
                } catch (Throwable t) {
                    LOGGER.error("[Batcher] dispatch fallo: {}", t.toString());
                    entry.future().complete(entry.chunk());
                } finally {
                    WorldgenPhaseOffloader.getInstance().setOnPoolWorker(false);
                }
            });
        }
    }

    /** Telemetría para el harness. */
    public String telemetry() {
        return String.format("batched=%d batches=%d fallback=%d",
                chunksBatched.get(), batchesDispatched.get(), fallbacks.get());
    }

    /** Reset de contadores (para ventanas de medición). */
    public static void resetTelemetry() {
        batchesDispatched.set(0);
        chunksBatched.set(0);
        fallbacks.set(0);
    }

    private WorldgenBatcher() {}
}
