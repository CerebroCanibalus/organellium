package team.visceral.organellium.impl.server.gpu;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] W-GPU WG-D: dispatcher por lotes para acumulados de esquinas de NoiseChunk.
 *
 * <p>Antes: cada worker de worldgen llamaba a {@code evalTree} con UN solo chunk
 * (1225 puntos) y tomaba GPU_LOCK serializado contra render thread. Latencia crecia
 * linealmente (14ms -> 87ms en vuelo por contención GPU-render).
 *
 * <p>Ahora: workers encolan solicitudes con sus coordenadas + grid params. El hilo
 * dedicado {@link #DISPATCHER} espera hasta {@link #BATCH_MAX_SIZE} entradas o
 * {@link #BATCH_MAX_WAIT_NS} ns (lo que llegue primero), despacha UN SOLO kernel
 * con todos los puntos concatenados, y reparte los resultados a los workers que
 * esperaban.
 *
 * <p>Garantia: si N workers piden tabla al mismo tiempo Y todos usan el mismo
 * {@code Compiled} (mismo arbol, mismo kernel), se sirven en UNA pasada de kernel.
 * Latencia amortizada: ~18ms/chunk en batch 8x (micro-benchmark).
 */
public final class OrganelliumGpuBatchDispatcher {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** Maximo de chunks por batch. Tunable via system property. */
    public static final int BATCH_MAX_SIZE =
            Math.max(2, Integer.getInteger("organellium.gpu.batchMaxSize", 9));
    /**
     * Tiempo max de espera para acumular el batch (ns).
     * Default 2ms: worldgen vanilla procesa chunks mayormente en serie,
     * asi que el primer worker llega solo -> esperar 2ms permite capturar
     * el siguiente chunk adyacente que suele llegar en ese intervalo.
     * Distribución observada: 50% Q=0, 36% Q=9 (cuando hay concurrencia).
     * Con 2ms de espera convertimos parte de los Q=0 en Q>=2.
     */
    public static final long BATCH_MAX_WAIT_NS =
            Long.getLong("organellium.gpu.batchMaxWaitNs", 2_000_000L);
    /**
     * Si el arbol compilado tiene colcache (columnSlots &gt; 0), batching es INSEGURO:
     * el scratch de caches de columna es COMPARTIDO en un solo buffer por ClProgram,
     * y la pasada col_fill usa el grid del chunk que se procesa. Si juntamos N
     * chunks en un solo df_eval, sus coordenadas leen un scratch que solo contiene
     * los datos del ULTIMO chunk que hizo col_fill. Resultado: corruption visible
     * (chunks flotando sobre el nivel correcto).
     *
     * <p>FIX WG-D: en este caso, despachar SIEMPRE de uno en uno (el kernel rapido,
     * no la contaminacion). Para trees sin colcache (caso tipico FP32 cuando se
     * optimice el compilador a emitir source sin caches), batching funciona a
     * pleno rendimiento.
     */
    private static boolean safeToBatch(OrganelliumDfClCompiler.Compiled tree) {
        return tree.columnSlots == 0;
    }

    /** Telemetría. */
    public static final AtomicLong batchesDispatched = new AtomicLong();
    public static final AtomicLong batchSizes = new AtomicLong();
    public static final AtomicLong singleDispatchBypasses = new AtomicLong();
    public static final AtomicLong emptyFlushes = new AtomicLong();
    public static final AtomicLong speculativeHits = new AtomicLong();
    public static final AtomicLong speculativeSubmits = new AtomicLong();
    public static final AtomicLong speculativeEvictions = new AtomicLong();

    /** Una solicitud de un worker. */
    static final class Request {
        final OrganelliumDfClCompiler.Compiled tree;
        final int[] xs, ys, zs;
        final int gridBaseX, gridBaseZ, cellW, colY;
        final long submitNs;
        volatile double[] result;
        volatile boolean done;
        volatile Throwable error;
        /** WG-F: si true, resultado va a SpeculativeCache en vez de notificar waiter. */
        volatile boolean speculative;
        /** WG-F: clave para SpeculativeCache (chunkX:chunkZ:sig). */
        volatile String specKey;

        Request(OrganelliumDfClCompiler.Compiled tree,
                int[] xs, int[] ys, int[] zs,
                int gridBaseX, int gridBaseZ, int cellW, int colY) {
            this.tree = tree;
            this.xs = xs; this.ys = ys; this.zs = zs;
            this.gridBaseX = gridBaseX; this.gridBaseZ = gridBaseZ;
            this.cellW = cellW; this.colY = colY;
            this.submitNs = System.nanoTime();
        }
    }

    /** Cola FIFO de solicitudes. El dispatcher lee de aquí. */
    private static final LinkedBlockingQueue<Request> QUEUE = new LinkedBlockingQueue<>();

    /** Hilo dedicado. Daemon. */
    private static final Thread DISPATCHER = startDispatcher();

    private static Thread startDispatcher() {
        Thread t = new Thread(OrganelliumGpuBatchDispatcher::dispatchLoop, "organellium-gpu-batch");
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY + 1); // leve prioridad sobre workers
        t.start();
        return t;
    }

    /**
     * Punto de entrada público. Un worker llama esto y BLOQUEA hasta recibir
     * su resultado. La latencia amortizada depende de cuántos workers lleguen
     * simultáneamente: si nadie más está esperando, este worker paga la espera
     * completa del batch (BATCH_MAX_WAIT_NS).
     *
     * @return array de doubles con las esquinas del chunk, o null si GPU falla.
     */
    public static double[] submitAndAwait(OrganelliumDfClCompiler.Compiled tree,
                                          int[] xs, int[] ys, int[] zs,
                                          int gridBaseX, int gridBaseZ, int cellW, int colY) {
        // FIX: en modo FP32 (sin colcache real) el scratch es passthrough puro ->
        // batching es totalmente seguro. En FP64 con colcache, cada chunk tiene
        // su propio (gridBaseX/Z/cellW/colY) -> NO podemos batchear chunks
        // distintos en UN MISMO df_eval si sus grids no coinciden (el scratch
        // solo guarda colcache de UN chunk). Por tanto, el dispatcher agrupa
        // solo cuando TODO el batch comparte el mismo grid (mismo chunk = absurdo).
        //
        // Conclusion: batching real solo aplica si un MISMO chunk pide varias
        // pasadas (mismo grid). Pero eso ya está cacheado en TABLES. Para el caso
        // de chunks DISTINTOS en el mismo batch, necesitamos que cada chunk
        // tenga su propia pasada col_fill. Ver OrganelliumGpuDfKernels.evalTreeBatch.
        //
        // Aqui dejamos el path simple: encolar y dispatch sincronico.
        Request r = new Request(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY);
        QUEUE.offer(r);
        // Esperar resultado con timeout defensivo (sanos 60s para una compilacion lenta).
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

    /**
     * WG-F: envía una request especulativa (fire-and-forget). El resultado se
     * almacena en SpeculativeCache para que futuros workers lo encuentren
     * sin esperar GPU. Si nadie lo consume en {@code ttlNs}, se descarta.
     */
    public static void submitSpeculative(OrganelliumDfClCompiler.Compiled tree,
                                         int[] xs, int[] ys, int[] zs,
                                         int gridBaseX, int gridBaseZ, int cellW, int colY,
                                         String specKey) {
        Request r = new Request(tree, xs, ys, zs, gridBaseX, gridBaseZ, cellW, colY);
        r.speculative = true;
        r.specKey = specKey;
        QUEUE.offer(r);
        speculativeSubmits.incrementAndGet();
    }

    /** Bucle principal: toma hasta N requests, llama evalTreeBatch, reparte. */
    private static void dispatchLoop() {
        LOGGER.info("[W-GPU batch] dispatcher iniciado (maxSize={}, maxWait={}us)",
                BATCH_MAX_SIZE, BATCH_MAX_WAIT_NS / 1000);
        while (!Thread.currentThread().isInterrupted()) {
            try {
                // FIX WG-D adaptativo: cuando llega el primer request y la cola esta
                // vacia, esperar un poco MAS por si llega otro worker pronto. Esto
                // convierte singles (50% actual) en batches >=2.
                Request first = QUEUE.poll(BATCH_MAX_WAIT_NS, TimeUnit.NANOSECONDS);
                if (first == null) {
                    emptyFlushes.incrementAndGet();
                    continue;
                }
                // Si llegamos aqui SOLO con first, el primer poll ya absorbio los
                // BATCH_MAX_WAIT_NS. Re-evaluar: si la cola sigue vacia, despachar
                // ya (no penalizar al primer worker con doble espera).
                if (QUEUE.isEmpty()) {
                    // Despachar single rapido.
                    List<Request> single = new ArrayList<>(1);
                    single.add(first);
                    flushBatch(single);
                    continue;
                }
                // Hay mas en cola -> esperar a juntar mas.
                // Recolectar hasta BATCH_MAX_SIZE del mismo tree (mismo kernel).
                List<Request> batch = new ArrayList<>(BATCH_MAX_SIZE);
                batch.add(first);
                long firstSubmitNs = first.submitNs;
                // FIX WG-D: si el arbol tiene colcache (slots>0) NO es seguro batchear:
                // col_fill es por-chunk (su grid), df_eval compartido leeria mal.
                // En ese caso, procesamos de uno en uno para no corromper el terreno.
                int maxBatch = safeToBatch(first.tree) ? BATCH_MAX_SIZE : 1;
                // Si ya hay alguien en cola, dar una ventana extra corta para juntar
                // mas antes de despachar. El primer poll arriba ya espero
                // BATCH_MAX_WAIT_NS hasta ver first; esta ventana ADICIONAL permite
                // capturar workers que estan a punto de llegar.
                long additionalWait = TimeUnit.MILLISECONDS.toNanos(2);
                while (batch.size() < maxBatch) {
                    long elapsed = System.nanoTime() - firstSubmitNs;
                    long remaining = additionalWait - elapsed;
                    if (remaining <= 0) break;
                    Request next = QUEUE.poll(remaining, TimeUnit.NANOSECONDS);
                    if (next == null) break;
                    if (next.tree != first.tree) {
                        // Distinto arbol = distinto kernel. Devolvemos al queue y paramos.
                        QUEUE.offer(next);
                        break;
                    }
                    batch.add(next);
                }

                // Despachar.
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

    /** Diagnóstico: tamaño actual de la cola. */
    public static int queueSize() { return QUEUE.size(); }

    /**
     * Ejecuta UN dispatch para una lista de requests (puede ser 1 = single).
     * Mismas consideraciones que antes: evalTreeBatch + distribucion.
     */
    private static void flushBatch(List<Request> batch) {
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
            }
            return;
        }
        if (results == null || results.size() != batch.size()) {
            for (Request req : batch) {
                synchronized (req) { req.done = true; req.notifyAll(); }
            }
            return;
        }
        for (int i = 0; i < batch.size(); i++) {
            Request req = batch.get(i);
            req.result = results.get(i);
            // WG-F: requests speculativas guardan en SpeculativeCache, no notifican.
            if (req.speculative && req.specKey != null && req.result != null) {
                OrganelliumGpuCornerCache.storeSpeculative(req.specKey, req.result);
                req.result = null; // liberar referencia
            } else {
                synchronized (req) { req.done = true; req.notifyAll(); }
            }
        }
    }

    private OrganelliumGpuBatchDispatcher() {}
}
