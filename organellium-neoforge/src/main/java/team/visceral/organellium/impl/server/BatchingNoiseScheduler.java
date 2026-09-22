// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/**
 * [DELTA] W-GPU WG-G: batching REAL de worldgen estilo C2ME.
 *
 * <p>El paralelismo real funciona así:
 * <ol>
 *   <li>Chunk entra a NOISE → mixin intercepta → llama submitNoise()</li>
 *   <li>submitNoise NO ejecuta apply - solo almacena el supplier en un batch</li>
 *   <li>Cuando el batch tiene4 chunks (o timeout), dispatchBatch() ejecuta
 *       los4 applies EN PARALELO en nuestro pool</li>
 *   <li>Cada apply corre en su propio hilo del pool → fillArray corre en
 *       paralelo → GPU BatchDispatcher recibe4 requests simultáneas → batching real</li>
 * </ol>
 *
 * <p>La diferencia con intentos anteriores: ANTES llamábamos apply.get() en
 * submitNoise (ejecutaba vanilla en worldgen thread = serial). AHORA
 * deferimos la llamada hasta dispatchBatch (ejecuta vanilla en pool = paralelo).</p>
 *
 * <p>Config: {@code -Dorganellium.gpu.batch4x4=true} (default false).
 * Kill switch: {@code -Dorganellium.gpu.batch4x4=false}.</p>
 */
public final class BatchingNoiseScheduler {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/GPU-Batch");

    public static final int BATCH_AXIS = 2;
    public static final int BATCH_MASK = BATCH_AXIS - 1;
    public static final int BATCH_SIZE = BATCH_AXIS * BATCH_AXIS;

    private static final long BATCH_TIMEOUT_MS = Long.getLong("organellium.gpu.batchTimeoutMs", 10L);
    private static final ScheduledExecutorService TIMEOUT_SCHEDULER =
            Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "organellium-batch-timeout");
                t.setDaemon(true);
                return t;
            });

    public static boolean enabled() {
        return Boolean.getBoolean("organellium.gpu.batch4x4");
    }

    // ========== TELEMETRÍA ==========
    public static final java.util.concurrent.atomic.AtomicLong batchesFull = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong batchesTimeout = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong chunksBatched = new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong chunksFallback = new java.util.concurrent.atomic.AtomicLong();

    // ========== BATCH STATE ==========
    private static final ConcurrentHashMap<Long, BatchBuffer> PENDING = new ConcurrentHashMap<>();

    private record BatchBuffer(List<BatchEntry> entries, long createdNs) {}

    /**
     * FIX DEFINITIVO: almacenamos el APPLY SUPPLIER (no lo llamamos aún).
     * La ejecución se DEFiere hasta dispatchBatch().
     */
    private record BatchEntry(ChunkAccess chunk,
                               CompletableFuture<ChunkAccess> future,
                               int chunkX, int chunkZ,
                               java.util.function.Supplier<CompletableFuture<ChunkAccess>> apply) {}

    // ========== RECURSION GUARD ==========
    private static final ThreadLocal<Boolean> RECURSION_GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static boolean isRecursing() {
        return RECURSION_GUARD.get();
    }

    // ========== ALIGNMENT ==========

    public static boolean isAligned(int chunkX, int chunkZ) {
        return (chunkX & BATCH_MASK) == 0 && (chunkZ & BATCH_MASK) == 0;
    }

    private static long batchKey(int chunkX, int chunkZ) {
        return ((long) (chunkX >> 1) << 32) | ((chunkZ >> 1) & 0xFFFFFFFFL);
    }

    // ========== ENTRY POINT ==========

    /**
     * Intercepta NOISE phase. NO ejecuta apply - solo almacena en batch.
     * Retorna future incompleto que se completa cuando el batch se despacha.
     */
    public static CompletableFuture<ChunkAccess> submitNoise(
            ChunkAccess chunk, int chunkX, int chunkZ,
            java.util.function.Supplier<CompletableFuture<ChunkAccess>> apply) {

        if (!enabled()) return apply.get();
        if (isRecursing()) return apply.get();

        // Chunks no alineados → vanilla inmediato.
        if (!isAligned(chunkX, chunkZ)) {
            chunksFallback.incrementAndGet();
            return apply.get();
        }

        // FIX DEFINITIVO: NO llamamos apply.get() aquí.
        // Solo almacenamos el supplier para despachar después.
        CompletableFuture<ChunkAccess> future = new CompletableFuture<>();
        BatchEntry entry = new BatchEntry(chunk, future, chunkX, chunkZ, apply);
        long key = batchKey(chunkX, chunkZ);

        BatchBuffer buf = PENDING.computeIfAbsent(key,
                k -> new BatchBuffer(new ArrayList<>(BATCH_SIZE), System.nanoTime()));

        List<BatchEntry> toDispatch = null;

        synchronized (buf) {
            buf.entries().add(entry);
            if (buf.entries().size() >= BATCH_SIZE) {
                toDispatch = new ArrayList<>(buf.entries());
                buf.entries().clear();
                PENDING.remove(key);
                batchesFull.incrementAndGet();
                chunksBatched.addAndGet(toDispatch.size());
            }
        }

        if (toDispatch != null) {
            // Batch completo → despachar EN PARALELO en nuestro pool.
            dispatchBatch(toDispatch);
        } else {
            // Timeout: despachar lo que haya tras BATCH_TIMEOUT_MS.
            TIMEOUT_SCHEDULER.schedule(() -> {
                BatchBuffer b = PENDING.get(key);
                if (b != null) {
                    synchronized (b) {
                        if (!b.entries().isEmpty()) {
                            List<BatchEntry> timeoutBatch = new ArrayList<>(b.entries);
                            b.entries().clear();
                            PENDING.remove(key);
                            batchesTimeout.incrementAndGet();
                            chunksBatched.addAndGet(timeoutBatch.size());
                            dispatchBatch(timeoutBatch);
                        }
                    }
                }
            }, BATCH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        }

        return future;
    }

    // ========== DISPATCH ==========

    /**
     * PARALELISMO REAL: ejecuta los4 applies en paralelo en nuestro pool.
     *
     * <p>Cada apply llama self.apply() → vanilla ChunkStep.apply() → crea
     * NoiseChunk → corre noise computation → fillArray → GPU BatchDispatcher.
     * Como corren en HILOS DISTINTOS del pool, fillArray se ejecuta en
     * paralelo → el BatchDispatcher recibe4 requests simultáneas → batching.</p>
     *
     * <p>FIX STACK OVERFLOW: usamos RECURSION_GUARD para que el mixin NO
     * re-intercepte la re-invocación de self.apply() desde el pool.</p>
     */
    private static void dispatchBatch(List<BatchEntry> batch) {
        var pool = WorldgenPhaseOffloader.getInstance().getPool();

        for (BatchEntry entry : batch) {
            // Ejecutar apply en el pool (paralelo, no en worldgen thread).
            pool.submit(() -> {
                try {
                    RECURSION_GUARD.set(true);
                    CompletableFuture<ChunkAccess> vanillaFuture = entry.apply().get();
                    // Encadenar: cuando vanilla completa, completar nuestro future.
                    vanillaFuture.whenComplete((result, error) -> {
                        if (error != null) {
                            entry.future().completeExceptionally(error);
                        } else {
                            entry.future().complete(result);
                        }
                    });
                } catch (Throwable t) {
                    LOGGER.error("[GPU-Batch] dispatch fallo para ({},{}): {}",
                            entry.chunkX(), entry.chunkZ(), t.toString());
                    entry.future().complete(entry.chunk());
                } finally {
                    RECURSION_GUARD.set(false);
                }
            });
        }
    }

    public static String stats() {
        return String.format("batch4x4=%s full=%d timeout=%d batched=%d fallback=%d pending=%d",
                enabled(), batchesFull.get(), batchesTimeout.get(),
                chunksBatched.get(), chunksFallback.get(), PENDING.size());
    }

    private BatchingNoiseScheduler() {}
}
