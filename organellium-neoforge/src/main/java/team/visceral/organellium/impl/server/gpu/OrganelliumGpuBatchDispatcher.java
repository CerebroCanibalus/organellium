// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.gpu;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] W-GPU WG-D/G: dispatcher por lotes reactivos.
 *
 * <p>Workers encolan solicitudes. El dispatcher acumula requests del mismo
 * tree (mismo kernel) y despacha cuando hay varios en cola O cuando expira
 * un timeout corto. Con worldgen paralelizado (NOISE offloaded), múltiples
 * chunks llegan simultáneamente → batching natural.
 *
 * <p>Chunks alineados a4×4 se marcan para batching prioritario (_bonus,
 * no gate). Chunks no alineados se despachan igual pero sin prioridad.
 */
public final class OrganelliumGpuBatchDispatcher {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    // ========== CONFIGURACIÓN ==========
    public static final int BATCH_AXIS =
            Math.max(1, Integer.getInteger("organellium.gpu.batchAxis", 2));
    public static final int BATCH_AXIS_MASK = BATCH_AXIS - 1;
    public static final int BATCH_CHUNKS = BATCH_AXIS * BATCH_AXIS;
    public static final int BATCH_MAX_SIZE =
            Math.max(2, Integer.getInteger("organellium.gpu.batchMaxSize", BATCH_CHUNKS));
    public static final long BATCH_MAX_WAIT_NS =
            Long.getLong("organellium.gpu.batchMaxWaitNs", 3_000_000L); // 3ms

    private static boolean safeToBatch(OrganelliumDfClCompiler.Compiled tree) {
        return tree.columnSlots == 0;
    }

    // ========== TELEMETRÍA ==========
    public static final AtomicLong batchesDispatched = new AtomicLong();
    public static final AtomicLong batchSizes = new AtomicLong();
    public static final AtomicLong singleDispatchBypasses = new AtomicLong();
    public static final AtomicLong alignedDispatches = new AtomicLong();
    public static final AtomicLong unalignedDispatches = new AtomicLong();
    public static final AtomicLong emptyFlushes = new AtomicLong();
    public static final AtomicLong speculativeHits = new AtomicLong();
    public static final AtomicLong speculativeSubmits = new AtomicLong();
    public static final AtomicLong speculativeEvictions = new AtomicLong();

    /** Request de un worker. */
    static final class Request {
        final OrganelliumDfClCompiler.Compiled tree;
        final int[] xs, ys, zs;
        final int gridBaseX, gridBaseZ, cellW;
        final int colY;
        final int chunkX, chunkZ;
        final long submitNs;
        volatile double[] result;
        volatile boolean done;
        volatile Throwable error;
        volatile boolean speculative;
        volatile String specKey;
        /** Set by submitAsync() so the dispatcher can complete the future without monitor tricks. */
        CompletableFuture<double[]> future;

        Request(OrganelliumDfClCompiler.Compiled tree,
                int[] xs, int[] ys, int[] zs,
                int gridBaseX, int gridBaseZ, int cellW, int colY,
                int chunkX, int chunkZ) {
            this.tree = tree;
            this.xs = xs; this.ys = ys; this.zs = zs;
            this.gridBaseX = gridBaseX; this.gridBaseZ = gridBaseZ;
            this.cellW = cellW; this.colY = colY;
            this.chunkX = chunkX; this.chunkZ = chunkZ;
            this.submitNs = System.nanoTime();
        }
    }

    private static final LinkedBlockingQueue<Request> QUEUE = new LinkedBlockingQueue<>();

    private static final Thread DISPATCHER = startDispatcher();

    private static Thread startDispatcher() {
        Thread t = new Thread(OrganelliumGpuBatchDispatcher::dispatchLoop, "organellium-gpu-batch");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY + 1);
        t.start();
        return t;
    }

    // ========== ALIGNMENT (bonus, no gate) ==========
    public static boolean isAligned(int chunkX, int chunkZ) {
        return (chunkX & BATCH_AXIS_MASK) == 0 && (chunkZ & BATCH_AXIS_MASK) == 0;
    }

    // ========== ENTRY POINTS ==========

    public static double[] submitAndAwait(OrganelliumDfClCompiler.Compiled tree,
                                          int[] xs, int[] ys, int[] zs,
                                          int gridBaseX, int gridBaseZ, int cellW, int colY,
                                          int chunkX, int chunkZ) {
        Request r = new Request(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY, chunkX, chunkZ);
        if (isAligned(chunkX, chunkZ)) alignedDispatches.incrementAndGet();
        else unalignedDispatches.incrementAndGet();
        QUEUE.offer(r);
        return awaitResult(r);
    }

    /** Sobrecarga sin chunkX/chunkZ (compat). */
    public static double[] submitAndAwait(OrganelliumDfClCompiler.Compiled tree,
                                          int[] xs, int[] ys, int[] zs,
                                          int gridBaseX, int gridBaseZ, int cellW, int colY) {
        Request r = new Request(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY, 0, 0);
        QUEUE.offer(r);
        return awaitResult(r);
    }

    public static void submitSpeculative(OrganelliumDfClCompiler.Compiled tree,
                                         int[] xs, int[] ys, int[] zs,
                                         int gridBaseX, int gridBaseZ, int cellW, int colY,
                                         String specKey) {
        Request r = new Request(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY, 0, 0);
        r.speculative = true;
        r.specKey = specKey;
        QUEUE.offer(r);
        speculativeSubmits.incrementAndGet();
    }

    /**
     * FASE 1.D — Async entry point. Returns a {@link CompletableFuture} that the
     * dispatcher completes when the GPU batch resolves. Cytoplasm's
     * {@code AsyncStatus.upgrade} consumes this future directly.
     *
     * <p>Speculative submissions are still allowed (returns a completed-failed
     * future immediately — caller decides whether to retry non-speculatively).</p>
     */
    public static CompletableFuture<double[]> submitAsync(OrganelliumDfClCompiler.Compiled tree,
                                                           int[] xs, int[] ys, int[] zs,
                                                           int gridBaseX, int gridBaseZ, int cellW, int colY,
                                                           int chunkX, int chunkZ) {
        Request r = new Request(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY, chunkX, chunkZ);
        CompletableFuture<double[]> future = new CompletableFuture<>();
        r.future = future;
        if (isAligned(chunkX, chunkZ)) alignedDispatches.incrementAndGet();
        else unalignedDispatches.incrementAndGet();
        QUEUE.offer(r);
        return future;
    }

    private static double[] awaitResult(Request r) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
        synchronized (r) {
            while (!r.done && r.error == null && System.nanoTime() < deadline) {
                try {
                    long wait = Math.min(100, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                    if (wait <= 0) break;
                    r.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return null;
                }
            }
        }
        if (r.error != null) {
            LOGGER.warn("[W-GPU batch] request error: {}", r.error.toString());
            return null;
        }
        return r.result;
    }

    // ========== DISPATCH LOOP ==========

    private static void dispatchLoop() {
        LOGGER.info("[W-GPU batch] dispatcher iniciado (batchAxis={} chunkSize={} maxWait={}us)",
                BATCH_AXIS, BATCH_CHUNKS, BATCH_MAX_WAIT_NS / 1000);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Request first = QUEUE.poll(BATCH_MAX_WAIT_NS, TimeUnit.NANOSECONDS);
                if (first == null) {
                    emptyFlushes.incrementAndGet();
                    continue;
                }

                // Speculativas → single.
                if (first.speculative) {
                    flushBatch(List.of(first));
                    continue;
                }

                // Single rápido si la cola está vacía.
                if (QUEUE.isEmpty()) {
                    flushBatch(List.of(first));
                    continue;
                }

                // Batch adaptativo: recolectar del mismo tree.
                List<Request> batch = new ArrayList<>(BATCH_MAX_SIZE);
                batch.add(first);
                long firstSubmitNs = first.submitNs;
                int maxBatch = safeToBatch(first.tree) ? BATCH_MAX_SIZE : 1;
                long additionalWait = TimeUnit.MILLISECONDS.toNanos(3);
                while (batch.size() < maxBatch) {
                    long elapsed = System.nanoTime() - firstSubmitNs;
                    long remaining = additionalWait - elapsed;
                    if (remaining <= 0) break;
                    Request next = QUEUE.poll(remaining, TimeUnit.NANOSECONDS);
                    if (next == null) break;
                    if (next.tree != first.tree) {
                        QUEUE.offer(next);
                        break;
                    }
                    batch.add(next);
                }
                flushBatch(batch);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            } catch (Throwable t) {
                LOGGER.error("[W-GPU batch] dispatcher error no fatal: {}", t.toString());
            }
        }
        LOGGER.warn("[W-GPU batch] dispatcher terminado");
    }

    public static int queueSize() { return QUEUE.size(); }

    // ========== FLUSH ==========

    static void flushBatch(List<Request> batch) {
        if (batch.isEmpty()) return;
        Request first = batch.get(0);
        if (batch.size() == 1) {
            singleDispatchBypasses.incrementAndGet();
        } else {
            batchSizes.addAndGet(batch.size());
            batchesDispatched.incrementAndGet();
        }
        List<int[]> xsB = new ArrayList<>(batch.size());
        List<int[]> ysB = new ArrayList<>(batch.size());
        List<int[]> zsB = new ArrayList<>(batch.size());
        List<int[]> gridB = new ArrayList<>(batch.size());
        for (Request req : batch) {
            xsB.add(req.xs); ysB.add(req.ys); zsB.add(req.zs);
            gridB.add(new int[]{req.gridBaseX, req.gridBaseZ, req.cellW, req.colY});
        }
        List<double[]> results;
        try {
            results = OrganelliumGpuDfKernels.evalTreeBatch(
                    first.tree, xsB, ysB, zsB, gridB);
        } catch (Throwable t) {
            LOGGER.warn("[W-GPU batch] dispatch fallo: {}", t.toString());
            for (Request req : batch) {
                req.error = t;
                synchronized (req) { req.done = true; req.notifyAll(); }
                if (req.future != null) {
                    req.future.completeExceptionally(t);
                }
            }
            return;
        }
        if (results == null || results.size() != batch.size()) {
            for (Request req : batch) {
                synchronized (req) { req.done = true; req.notifyAll(); }
                if (req.future != null) {
                    req.future.complete(null);
                }
            }
            return;
        }
        for (int i = 0; i < batch.size(); i++) {
            Request req = batch.get(i);
            req.result = results.get(i);
            if (req.speculative && req.specKey != null && req.result != null) {
                OrganelliumGpuCornerCache.storeSpeculative(req.specKey, req.result);
                req.result = null;
            } else {
                synchronized (req) { req.done = true; req.notifyAll(); }
            }
            if (req.future != null) {
                if (req.error != null) {
                    req.future.completeExceptionally(req.error);
                } else {
                    req.future.complete(req.result);
                }
            }
        }
    }

    private OrganelliumGpuBatchDispatcher() {}
}
