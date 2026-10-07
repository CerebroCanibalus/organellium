// [DELTA] Organellium (2026-10-06) - Module: neoforge - ADR 0012 F1 (own-flow v2)
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * F1 - scheduler por CAPAS: dueno del ORDER de reanudacion de las tareas de
 * generacion, reutilizando la barrera de capa de vanilla tal cual.
 *
 * <p><b>Por que (ADR 0012)</b>: vanilla reanuda cada {@link ChunkGenerationTask}
 * via {@code worldgenMailbox.tell(...)} con prioridad = distancia al jugador =
 * OLA RADIAL. E2 midio que eso es el resorte: D = 99% de la espera (la banda-ahead
 * de SS r~8-11 se sirve ULTIMO y todos la esperan; D ~= banda/tasa, ecuacion
 * verificada en 6 corridas). El prewarm (E3) no pudo atacarlo porque los tickets
 * no reordenan la cola. Solo el DUENO del orden puede servir por criticidad.</p>
 *
 * <p><b>F1 = equivalencia</b>: mismo maquinaria de vanilla (task, scheduleLayer,
 * futuros, claims, releaseClaim - TODO dentro de runUntilWait), solo cambia el
 * medio de despacho: UN hilo propio ({@code organellium-sched}) con cola
 * prioritaria en vez del mailbox por distancia. Orden de F1 = distancia Chebyshev
 * al origen (equivalente al queueLevel del player en el centro del pregen),
 * desempate por (x,z) = DETERMINISTA. F2 cambiara la prioridad a criticidad.</p>
 *
 * <p><b>Lo que NO toca</b>: tickets/DistanceManager (admision = vanilla + pregen
 * driver), {@code holder.applyStep} (pasos inline donde corre el drain), unload.
 * El universo de tareas entra por {@link #submitAll} desde
 * {@code MixinChunkMapOwnScheduling} (overworld-only, fix P6).</p>
 *
 * <p>Kill switch: flag {@code organellium.scheduler} (default OFF = vanilla
 * exacto). Pedagogia P6: sin gates de anillo - <b>jamas programar lo que no esta
 * listo NUESTROSELLOS</b>; la barrera de capa de vanilla ya hace el "no despachar
 * hasta que la capa anterior completa" y no puede dejar chunks plantados.</p>
 */
public final class LayerScheduler {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/LayerSched");

    /** Flag ya reenviado en build.gradle.kts (verificado en scheduler-design.md). */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.scheduler");

    /**
     * F2 - ORDEN POR CRITICIDAD (la palanca E2). Con OFF (=F1) la cola ordena por
     * distancia (equivalencia al sorter de vanilla). Con ON ordena por
     * {@code scheduledStatus} ASC: primero las tareas cuya PROXIMA capa es temprana
     * (los SS de la banda-ahead r~11 que todos esperan - D = 99% de la espera),
     * despues los receivers. Los indices solo suben (cada task avanza su capa en
     * el drain) -> no hay suministro infinito de indices bajos -> sin starvation.
     *
     * <p>Estabilidad de la clave: {@code scheduledStatus} solo lo escribe el hilo
     * de drain dentro de runUntilWait (cuando la task NO esta en la cola); mientras
     * esta encolada el valor es estable. Lecturas cross-thread del comparator =
     * orden heuristic rancio como mucho (referencias atomicas), jamas corrupcion.</p>
     */
    public static final boolean CRITICAL_ORDER =
            Boolean.getBoolean("organellium.scheduler.critical");

    /** Orden determinista F1: distancia Chebyshev al origen, desempate (x,z).
     *  DEBE declararse ANTES de INSTANCE: los initializers de instancia corren
     *  durante `new LayerScheduler()` y un ORDER null = PBQ con orden natural
     *  -> ClassCastException (bug F1 2026-10-07). */
    private static final Comparator<ChunkGenerationTask> ORDER = (a, b) -> {
        if (CRITICAL_ORDER) {
            int la = layerIndex(a);
            int lb = layerIndex(b);
            if (la != lb) {
                return Integer.compare(la, lb);
            }
        }
        int da = cheb(a);
        int db = cheb(b);
        if (da != db) {
            return Integer.compare(da, db);
        }
        int cx = Integer.compare(a.getCenter().getPos().x, b.getCenter().getPos().x);
        return cx != 0 ? cx : Integer.compare(a.getCenter().getPos().z, b.getCenter().getPos().z);
    };

    /** Capa actual de la task (null = nunca arranco -> EMPTY = -1 = primero). */
    private static int layerIndex(ChunkGenerationTask t) {
        net.minecraft.world.level.chunk.status.ChunkStatus s = t.scheduledStatus;
        return s == null ? -1 : s.getIndex();
    }

    private static int cheb(ChunkGenerationTask t) {
        ChunkPos p = t.getCenter().getPos();
        return Math.max(Math.abs(p.x), Math.abs(p.z));
    }

    private static final LayerScheduler INSTANCE = new LayerScheduler();

    public static LayerScheduler getInstance() {
        return INSTANCE;
    }

    private final PriorityBlockingQueue<ChunkGenerationTask> queue =
            new PriorityBlockingQueue<>(256, ORDER);
    private final AtomicBoolean threadStarted = new AtomicBoolean();
    private final AtomicInteger epoch = new AtomicInteger();
    /** Identidad del ChunkMap dueño: cambio de mundo -> purga (epoca nueva). */
    private volatile Object lastMap;

    // Telemetria (regla 14: visible, no a ciegas).
    public final LongAdder submitted = new LongAdder();
    public final LongAdder resumes = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failures = new LongAdder();
    private volatile long lastFailLogNanos;
    private volatile long lastTelemetryNanos;

    private LayerScheduler() {
    }

    /**
     * Entrada desde runGenerationTasks (server thread). Si el ChunkMap dueño
     * cambio (mundo nuevo/cierre), purga la cola y avanza la epoca: el drain
     * descarta tareas de epocas viejas al tomarlas.
     */
    public void accept(Object ownerMap, java.util.List<ChunkGenerationTask> pending) {
        if (!ENABLED) {
            return;
        }
        if (ownerMap != lastMap) {
            if (lastMap != null) {
                newEpoch();
                LOGGER.info("[LayerSched] mundo cambio -> epoca {}, cola purgada", epoch.get());
            }
            lastMap = ownerMap;
        }
        for (ChunkGenerationTask t : pending) {
            queue.add(t);
            submitted.increment();
        }
        if (!pending.isEmpty()) {
            ensureThread();
        }
    }

    /** Reanudacion encadenada (desde el future de la capa, cualquier hilo). */
    private void resubmit(ChunkGenerationTask task) {
        resumes.increment();
        queue.add(task);
    }

    private void ensureThread() {
        if (!threadStarted.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(this::drainLoop, "organellium-sched");
        t.setDaemon(true);
        t.setUncaughtExceptionHandler((th, ex) -> {
            LOGGER.error("[LayerSched] hilo muerto: {}", ex.toString());
            threadStarted.set(false);
        });
        t.start();
        LOGGER.info("[LayerSched] hilo organellium-sched arrancado (orden={})",
                CRITICAL_ORDER ? "criticidad (capa ASC)" : "distancia Chebyshev");
    }

    /**
     * Drain unico (equivalente al mailbox worldgen: UN hilo ejecuta la
     * bookkeeping de capas; las fases se desvian al pool via motor.enabled).
     */
    private void drainLoop() {
        int myEpoch = epoch.get();
        while (true) {
            ChunkGenerationTask task;
            try {
                task = queue.take();
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return;
            }
            if (epoch.get() != myEpoch) {
                // Mundo nuevo (o shutdown): descartar tareas de la epoca vieja.
                continue;
            }
            try {
                java.util.concurrent.CompletableFuture<?> f = task.runUntilWait();
                if (f == null) {
                    completed.increment();
                } else {
                    // Mismo encadenado que vanilla (thenRun -> runGenerationTask),
                    // solo que NUESTRA cola reanuda en vez del sorter.
                    f.thenRun(() -> resubmit(task));
                }
            } catch (Throwable ex) {
                failures.increment();
                long now = System.nanoTime();
                if (now - lastFailLogNanos > 5_000_000_000L) {
                    lastFailLogNanos = now;
                    LOGGER.error("[LayerSched] runUntilWait fallo ({} veces): {}",
                            failures.sum(), ex.toString());
                }
            }
            maybeTelemetry();
        }
    }

    /** Invalida las tareas encoladas de una epoca anterior (mundo nuevo). */
    private void newEpoch() {
        epoch.incrementAndGet();
        queue.clear();
        // El hilo drain sigue vivo (chequea epoca en cada take); NO se resetea
        // threadStarted aqui - solo el handler de muerte lo limpia.
    }

    private void maybeTelemetry() {
        long now = System.nanoTime();
        if (now - lastTelemetryNanos < 10_000_000_000L) {
            return;
        }
        lastTelemetryNanos = now;
        LOGGER.info("[LayerSched] {} ", telemetry());
    }

    public String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[LayerSched] encolados=%d submitidos=%d reanudados=%d completados=%d fallos=%d",
                queue.size(), submitted.sum(), resumes.sum(), completed.sum(), failures.sum());
    }
}
