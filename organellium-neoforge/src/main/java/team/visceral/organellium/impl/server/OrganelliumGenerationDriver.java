// [DELTA] Organellium (2026-09-21) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] Driver de generacion paralelo con ADMISION ESPACIAL - M1+M2 de
 * `docs/perf/plan-own-flow.md`.
 *
 * <h2>El cuello</h2>
 * Vanilla dirige TODA la generacion desde UN hilo (`ChunkMap.worldgenMailbox`):
 * `runGenerationTask` hace `mailbox.tell(...)` por task y se re-encola al completarse. El
 * offload movio el TRABAJO DE FASE fuera de ese hilo, pero el DIRIGIR (`runUntilWait`, el
 * fan-out de `scheduleLayer`, el re-encolado) sigue ahi -> es el punto de serializacion que
 * nos deja en <b>parallelism 2.11 contra el techo de Amdahl 2.84</b> (74%).
 *
 * <h2>Por que NO alcanza con paralelizar el driver (medido 2026-09-21)</h2>
 * {@code ChunkGenerationTask.scheduleLayer} NO toca solo su chunk: recorre {@code (2r+1)^2}
 * con {@code r = getRadiusForLayer(status)} = el radio ACUMULADO de dependencias, y llama
 * {@code applyStep} sobre <b>cada vecino</b>. Para {@code STRUCTURE_STARTS} ese radio es
 * <b>8</b> ({@code ChunkPyramid} lo pide a radio 8). Paralelizar sin mas hace que dos drivers
 * con huellas solapadas escriban el mismo chunk desde dos hilos -> vanilla lo caza con su
 * {@code ThreadingDetector}
 * ({@code ReportedException: Accessing PalettedContainer from multiple threads}).
 *
 * <p><b>La huella NO es el fan-out: es fan-out + ESCRITURA.</b> El fan-out aplica el STEP a
 * cada vecino dentro del radio acumulado (hasta 8), y CADA uno de esos steps escribe a su
 * propio {@code blockStateWriteRadius} (hasta 1: FEATURES, `ChunkPyramid` L39). La union es
 * <b>8 + 1 = 9</b> alrededor del centro.</p>
 *
 * <p><b>Eso es por que vanilla serializa el driver en un hilo.</b> El fan-out lo hace
 * inherentemente NO-LOCAL.</p>
 *
 * <h2>La solucion: admision espacial</h2>
 * El driver mantiene el conjunto de huellas EN VUELO y solo admite una task cuyos centros
 * esten a <b>Chebyshev >= 19</b> de todas las admitidas (radio 9 => disjuntas => sin
 * solapamiento). Las que no entran quedan en una cola y se admiten cuando se libera un lugar.
 *
 * <p>Esto tambien resuelve el conflicto con el orden RADIAL del chunk system: los 6 workers
 * reciben chunks de la misma anilla (vecinos entre si), asi que sin admision se serializarian
 * por el lock; la admision elige los que SI pueden correr juntos.</p>
 *
 * <p><b>No hay lock</b>: con footprints disjuntos no hace falta, y un lock de 19x19 sobre
 * stripes produciria colisiones masivas entre las propias tasks admitidas (6 tasks x 361
 * stripes en 8192 => la probabilidad de que dos compartan al menos una stripe es ~100%) -> se
 * serializarian solas, sin que nada lo delate.</p>
 *
 * <p><b>OJO con el {@code ThreadingDetector} de vanilla: NO es un safety net, es una mina.</b>
 * Hace aborto mutuo y, en el camino, el hilo que "falla en adquirir" termina adquiriendo el
 * permiso del semaforo y lo <b>FILTRA al tirar la excepcion</b> (asi esta escrito en vanilla:
 * asume que el juego va a crashear igual). Resultado: ese {@code PalettedContainer} queda
 * envenenado y TODO acceso posterior se bloquea para siempre -> el pregen se clava en rate
 * ~0.1 hasta comerse el timeout entero. Por eso una colision cuesta la corrida completa y hay
 * que acertar la huella A LA PRIMERA. El harness aborta al instante al ver la marca.</p>
 *
 * <p><b>No bloquea</b>: {@code run()} llama {@code runUntilWait} y, si devuelve un future,
 * re-despacha al completarse. Nunca se retiene un hilo esperando (leccion del
 * {@code FeaturesOrderGate}).</p>
 *
 * <p><b>OJO - no marcar {@code onPoolWorker}</b>: ese guard del offloader existe para que el
 * trabajo de fase re-invocado no se re-intercepte. Marcarlo aca haria que
 * {@code ChunkStepOffloadMixin} ejecute las fases INLINE en este hilo, perdiendo el offload.</p>
 *
 * <p>Flag {@code organellium.driver.parallel} (default OFF). Senal
 * {@code [MixinGate] ParallelDriver APLICADO}.</p>
 */
public final class OrganelliumGenerationDriver {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/GenerationDriver");

    /** Kill switch de runtime (default OFF). */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.driver.parallel");

    /**
     * Radio del FAN-OUT: el maximo radio ACUMULADO de dependencias, LEIDO DE LA PROPIA PIRAMIDE
     * de vanilla en runtime.
     *
     * <p>No se deriva a mano A PROPOSITO. Los radios ACUMULAN transitivamente
     * (`ChunkStep.Builder.buildAccumulatedDependencies` desplaza el radio del padre y mergea con
     * {@code ChunkStatus.max}), asi que el requerimiento "directo" de 8 NO es el techo: una
     * cadena de dos saltos puede dar 9 o mas. Dos intentos de derivarlo a mano dieron 8 y 9, y
     * los dos se quedaron cortos.</p>
     */
    private static final int FANOUT_RADIUS;

    /**
     * Radio de ESCRITURA maximo de un step, tambien leido de la piramide. El default es -1 =
     * <b>sin escrituras</b> ({@code WorldGenRegion.ensureCanWrite} exige {@code k <= radius});
     * FEATURES lo sube a 1.
     */
    private static final int WRITE_RADIUS;

    /**
     * Chebyshev minimo entre centros de dos tareas admitidas: huella = fan-out + escritura, y
     * dos huellas son disjuntas a partir de {@code 2*(r+escritura)+1}.
     */
    private static final int MIN_SEPARATION;

    /** Huella total (chunks de radio alrededor del centro) de una tarea admitida. */
    private static final int FOOTPRINT_RADIUS;

    /**
     * Entradas de la cola que mira cada barrido de `drainDeferred`.
     *
     * <p><b>Medido 2026-09-21</b>: sin tope, ese barrido corre en el SERVER thread en cada
     * `dispatch` (o sea, cada tick) y con una cola de miles de tareas revienta el MSPT
     * (5.76 -> 32.14 ms, +458%). La cola ROTA (las rechazadas van al final), asi que un tope
     * chico igual barre todo con el tiempo.</p>
     */
    private static final int DRAIN_SCAN_LIMIT = 64;

    /**
     * Hilos PROPIOS del driver. 0 = compartir el pool del offload de fases.
     *
     * <p>Compartirlo es un error de diseno: las tareas del driver ocupan los mismos 6 hilos que
     * el trabajo de fase, asi que el driver no AGREGA capacidad, la MUEVE (medido: workerTime
     * -83.9%). El driver es scheduling corto; el trabajo pesado es de las fases.</p>
     */
    private static final int DRIVER_THREADS = Integer.getInteger("organellium.driver.threads", 0);

    /** Cada cuantas tasks despachadas se loguea la telemetria (visibilidad de la admision). */
    private static final long TELEMETRY_EVERY = 2000;

    static {
        int fanout = 0;
        int write = 0;
        boolean ok = false;
        try {
            for (ChunkPyramid pyramid : new ChunkPyramid[]{ChunkPyramid.GENERATION_PYRAMID,
                    ChunkPyramid.LOADING_PYRAMID}) {
                for (ChunkStatus target : ChunkStatus.getStatusList()) {
                    ChunkStep step = pyramid.getStepTo(target);
                    write = Math.max(write, step.blockStateWriteRadius());
                    for (ChunkStatus status : ChunkStatus.getStatusList()) {
                        if (!status.isBefore(target)) {
                            continue;
                        }
                        try {
                            fanout = Math.max(fanout, step.getAccumulatedRadiusOf(status));
                        } catch (IllegalArgumentException ignored) {
                            // status fuera del rango de dependencias de este step: no aplica.
                        }
                    }
                }
            }
            ok = true;
        } catch (Throwable t) {
            LOGGER.error("[GenerationDriver] no se pudo leer la piramide; uso un colchon "
                    + "conservador. Si el detector dispara, ESTE es el numero a mirar.", t);
        }
        // Fallback deliberadamente generoso: preferimos serializar de mas antes que envenenar
        // un PalettedContainer (que se lleva puesta la corrida entera).
        FANOUT_RADIUS = ok ? fanout : 12;
        WRITE_RADIUS = ok ? Math.max(0, write) : 2;
        FOOTPRINT_RADIUS = FANOUT_RADIUS + WRITE_RADIUS;
        // Override para EXPERIMENTOS: con `organellium.section.lock` las escrituras ya son
        // mutuamente excluyentes, asi que la exclusion grande deja de ser necesaria para la
        // SEGURIDAD. Sirve para medir el TECHO de paralelismo (cuanto ganariamos si el orden
        // canonico de M3 estuviera resuelto). OJO: con huellas solapadas el ORDEN de las
        // escrituras entre chunks deja de ser determinista -> NO es configuracion de produccion.
        int override = Integer.getInteger("organellium.driver.separation", -1);
        MIN_SEPARATION = override > 0 ? override : 2 * FOOTPRINT_RADIUS + 1;
        LOGGER.info("[GenerationDriver] huella leida de la piramide vanilla: fanout={} "
                + "escritura={} -> huella={} separacion={}{}{}",
                FANOUT_RADIUS, WRITE_RADIUS, FOOTPRINT_RADIUS, MIN_SEPARATION,
                ok ? "" : " (FALLBACK: la lectura fallo)",
                override > 0 ? " (OVERRIDE de experimento)" : "");
    }

    private static final OrganelliumGenerationDriver INSTANCE = new OrganelliumGenerationDriver();

    /**
     * Candado de la admision. Hace falta de verdad: `tryAdmit` se llama desde el SERVER thread
     * (`dispatch`) y desde hilos del pool (`release` -> `drainDeferred`). Sin esto, dos hilos
     * pueden pasar el chequeo a la vez (ver el conjunto vacio, o sin la otra entrada todavia) y
     * admitir huellas SOLAPADAS -> colision. Medido 2026-09-21: worldgen-3 y worldgen-4
     * ejecutando FEATURES a la vez.
     */
    private final Object admissionLock = new Object();

    /** Centros admitidos (huellas en vuelo). Valor = identidad del slot; solo importa la clave. */
    private final Map<Long, Boolean> inFlight = new ConcurrentHashMap<>();
    /** Tasks que no entraron por conflicto de huella. Se drenan cuando se libera un lugar. */
    private final ConcurrentLinkedQueue<ChunkGenerationTask> deferred = new ConcurrentLinkedQueue<>();

    private final AtomicBoolean signalLogged = new AtomicBoolean();
    private final AtomicBoolean overflowLogged = new AtomicBoolean();

    /** Pool propio del driver (null = comparte el del offload de fases). */
    private final ExecutorService ownPool = createOwnPool();

    public final LongAdder admitted = new LongAdder();
    public final LongAdder deferredCount = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failed = new LongAdder();
    public final LongAdder inlineFallback = new LongAdder();
    public final LongAdder dispatched = new LongAdder();

    private OrganelliumGenerationDriver() {
    }

    public static OrganelliumGenerationDriver getInstance() {
        return INSTANCE;
    }

    private static ExecutorService createOwnPool() {
        if (DRIVER_THREADS <= 0) {
            return null;
        }
        java.util.concurrent.atomic.AtomicInteger n = new java.util.concurrent.atomic.AtomicInteger();
        return Executors.newFixedThreadPool(DRIVER_THREADS, r -> {
            Thread t = new Thread(r, "organellium-driver-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    /** Llamado desde el server thread con cada task pendiente de vanilla. */
    public void dispatch(ChunkGenerationTask task) {
        if (signalLogged.compareAndSet(false, true)) {
            LOGGER.info("[MixinGate] ParallelDriver APLICADO (flag organellium.driver.parallel={})",
                    ENABLED);
        }
        dispatched.increment();
        long d = dispatched.sum();
        if (d % TELEMETRY_EVERY == 0) {
            LOGGER.info(telemetry());
        }
        if (tryAdmit(task)) {
            submit(task);
        } else {
            deferredCount.increment();
            deferred.add(task);
        }
        // Una liberacion puede haber dejado lugar mientras llegaban estas tasks.
        drainDeferred();
    }

    /** La huella de esta task es disjunta de todas las admitidas? */
    private boolean tryAdmit(ChunkGenerationTask task) {
        int cx = task.getCenter().getPos().x;
        int cz = task.getCenter().getPos().z;
        synchronized (admissionLock) {
            for (long key : inFlight.keySet()) {
                int ox = (int) (key >> 32);
                int oz = (int) key;
                if (Math.abs(cx - ox) < MIN_SEPARATION && Math.abs(cz - oz) < MIN_SEPARATION) {
                    return false;
                }
            }
            admitted.increment();
            inFlight.put(key(cx, cz), Boolean.TRUE);
            return true;
        }
    }

    private void release(ChunkGenerationTask task) {
        int cx = task.getCenter().getPos().x;
        int cz = task.getCenter().getPos().z;
        synchronized (admissionLock) {
            inFlight.remove(key(cx, cz));
        }
        drainDeferred();
    }

    /** Admite lo que quepa de la cola (barrido ACOTADO; no gira). */
    private void drainDeferred() {
        int n = Math.min(deferred.size(), DRAIN_SCAN_LIMIT);
        for (int i = 0; i < n; i++) {
            ChunkGenerationTask t = deferred.poll();
            if (t == null) {
                return;
            }
            if (tryAdmit(t)) {
                submit(t);
            } else {
                deferred.add(t);
            }
        }
    }

    private void submit(ChunkGenerationTask task) {
        ExecutorService pool = ownPool != null ? ownPool : WorldgenPhaseOffloader.getInstance().getPool();
        try {
            pool.execute(() -> run(task));
        } catch (RejectedExecutionException e) {
            // Pool cerrado (shutdown en curso): no perder la task, correrla aca.
            inlineFallback.increment();
            if (overflowLogged.compareAndSet(false, true)) {
                LOGGER.warn("[GenerationDriver] pool rechazo; cayendo a ejecucion inline");
            }
            run(task);
        }
    }

    private void run(ChunkGenerationTask task) {
        try {
            CompletableFuture<?> wait = task.runUntilWait();
            if (wait != null) {
                // La task sigue viva: ya tiene su huella, re-despachar NO pasa por admision.
                wait.thenRun(() -> submit(task));
            } else {
                // Termino su status objetivo: liberar la huella y admitir lo diferido.
                completed.increment();
                release(task);
            }
        } catch (Throwable t) {
            failed.increment();
            release(task);
            LOGGER.error("[GenerationDriver] fallo dirigiendo una task de generacion", t);
        }
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    public String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[GenerationDriver] admitidas=%d diferidas=%d completadas=%d fallidas=%d "
                        + "enVuelo=%d cola=%d inline=%d",
                admitted.sum(), deferredCount.sum(), completed.sum(), failed.sum(),
                inFlight.size(), deferred.size(), inlineFallback.sum());
    }
}
