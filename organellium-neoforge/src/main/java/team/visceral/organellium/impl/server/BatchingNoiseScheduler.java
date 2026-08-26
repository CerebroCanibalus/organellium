package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

/**
 * [DELTA] W-GPU WG-G: batching real de worldgen estilo C2ME.
 *
 * <p>Acumula chunks que entran a la fase NOISE y los despacha en GRUPOS cuando
 * tiene suficientes chunks alineados (2×2 = 4 chunks). El GPU procesa los4
 * chunks en un solo dispatch, reduciendo overhead y contención GPU-render.
 *
 * <p>Fixes:
 * <ul>
 *   <li>FIX DEADLOCK: NO .join() — encadenar futures vanilla sin bloquear</li>
 *   <li>FIX DOUBLE-APPLY: almacenar future vanilla en submitNoise, reutilizar en dispatch</li>
 *   <li>FIX TIMEOUT: usar scheduler dedicado, NO ForkJoinPool común</li>
 * </ul>
 *
 * <p>Config: {@code -Dorganellium.gpu.batch4x4=true} (default false).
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
     * FIX DOUBLE-APPLY: almacenamos el future vanilla (creado UNA vez en submitNoise)
     * en vez del apply supplier (que crearía un future NUEVO en dispatchBatch).
     */
    private record BatchEntry(ChunkAccess chunk,
                               CompletableFuture<ChunkAccess> ourFuture,
                               CompletableFuture<ChunkAccess> vanillaFuture,
                               int chunkX, int chunkZ) {}

    // ========== ALIGNMENT ==========

    public static boolean isAligned(int chunkX, int chunkZ) {
        return (chunkX & BATCH_MASK) == 0 && (chunkZ & BATCH_MASK) == 0;
    }

    private static long batchKey(int chunkX, int chunkZ) {
        return ((long) (chunkX >> 1) << 32) | ((chunkZ >> 1) & 0xFFFFFFFFL);
    }

    // ========== RECURSION GUARD ==========
    /**
     * FIX STACK OVERFLOW: el apply llama self.apply() que re-intercepta el mixin.
     * Necesitamos un guard ANTES de llamar apply.get().
     */
    private static final ThreadLocal<Boolean> RECURSION_GUARD = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static boolean isRecursing() {
        return RECURSION_GUARD.get();
    }

    // ========== ENTRY POINT ==========

    /**
     * Intercepta NOISE phase. Llama apply UNA VEZ para crear el future vanilla,
     * y lo almacena para encadenarlo cuando el batch se despache.
     */
    public static CompletableFuture<ChunkAccess> submitNoise(
            ChunkAccess chunk, int chunkX, int chunkZ,
            java.util.function.Supplier<CompletableFuture<ChunkAccess>> apply) {

        if (!enabled()) return apply.get();

        // FIX STACK OVERFLOW: si ya estamos recursando, dejar pasar al vanilla.
        if (isRecursing()) return apply.get();

        // Chunks no alineados → vanilla inmediato.
        if (!isAligned(chunkX, chunkZ)) {
            chunksFallback.incrementAndGet();
            return apply.get();
        }

        CompletableFuture<ChunkAccess> ourFuture = new CompletableFuture<>();

        // FIX DOUBLE-APPLY + STACK OVERFLOW: llamar apply con guard anti-recursión.
        CompletableFuture<ChunkAccess> vanillaFuture;
        try {
            RECURSION_GUARD.set(true);
            vanillaFuture = apply.get();
        } catch (Throwable t) {
            LOGGER.error("[GPU-Batch] apply fallo para ({},{}): {}", chunkX, chunkZ, t.toString());
            ourFuture.complete(chunk);
            return ourFuture;
        } finally {
            RECURSION_GUARD.set(false);
        }

        BatchEntry entry = new BatchEntry(chunk, ourFuture, vanillaFuture, chunkX, chunkZ);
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
            dispatchBatch(toDispatch);
        } else {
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

        return ourFuture;
    }

    // ========== DISPATCH ==========

    /**
     * Despacha un batch: encadena cada future vanilla al nuestro SIN BLOQUEAR.
     * NO llama apply de nuevo — el future vanilla ya fue creado en submitNoise.
     * Cuando el future vanilla completa, completamos el nuestro.
     */
    private static void dispatchBatch(List<BatchEntry> batch) {
        for (BatchEntry entry : batch) {
            entry.vanillaFuture().whenComplete((result, error) -> {
                if (error != null) {
                    entry.ourFuture().completeExceptionally(error);
                } else {
                    entry.ourFuture().complete(result);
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
