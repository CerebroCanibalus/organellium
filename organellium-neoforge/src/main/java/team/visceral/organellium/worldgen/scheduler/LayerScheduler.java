// [DELTA] Organellium (2026-10-06) - Module: neoforge - ADR 0012 F1 (own-flow v2)
package team.visceral.organellium.worldgen.scheduler;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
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
 * prioritaria envez del mailbox por distancia. Orden de F1 = distancia Chebyshev
 * al origen (equivalente al queueLevel del player en el centro del pregen),
 * desempate por (x,z) = DETERMINISTA. F2 cambiara la prioridad a criticidad.
 * [SUPERSEDEED POR F1.6: ahora la clave primaria es el queueLevel real].</p>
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
 *
 * <p><b>F1.4 (2026-10-07): -28.3% con drain take-un-por-uno</b> (3/3 pares, cero
 * solape; MSPT +42%, parallelism 1.19 -&gt; 0.69, workerTime -81% = pool de fases
 * muerto de hambre). El extract vanilla (`ProcessorMailbox.run()`) prueba que la
 * estructura mono-hilo NO es el delta (vanilla despacha 1 task por dispatch al
 * executor = mas overhead por ciclo que nuestro take y aun asi gana): el delta es
 * CUANTO TRABAJA DISPONE el drain por ciclo y a que costo de locks. Por eso dos
 * cambios medicibles:</p>
 *
 * <p><b>A - OLA (batch)</b>: tras el {@code take()} que despierta al drain, se
 * vacia la PBQ con {@code drainTo} hasta {@link #BATCH} tareas Y SE EJECUTAN en
 * orden de prioridad: 1 adquisicion de lock de la PBQ por ola en vez de 1 por
 * tarea (el lock lo compiten los resubmit de los workers del pool). El orden
 * (distancia/criticidad) se preserva: drainTo hace pop de la cabeza del heap.</p>
 *
 * <p><b>E - PRESUPUESTO DE ADMISION</b>: {@code accept()} corre en el server
 * thread; su coste se mide (avg/max por llamada) contra el presupuesto
 * {@link #ADMIT_BUDGET_NS} y se expone en telemetria. Si max &gt; budget, el
 * resultado {@code EXCEDIDO} autoriza la diferida de cola (fuera del tick) en la
 * siguiente iteracion - el cap por construccion vive en {@link #ADMIT_MAX_PER_CALL}.
 * La sonda {@code ocupado/ventana} del drain (tiempo en runUntilWait vs ventana
 * de 10s) es la que decide si el cuello es DRENAJE (ola ayuda) o INSUMO
 * (orden/dependencias).</p>
 *
 * <p><b>F1.6 - URGENCIA (2026-10-07, opcion 1 del veredicto F1.5)</b>: el
 * orden vuelve a ser el CONTRATO COMPLETO, no solo la mecanica (regla 17
 * ampliada 2026-10-07). Clave primaria = {@code holder.getQueueLevel()} ASC =
 * la INFORMACION del peticionario que F1.4/F1.5 descartaron, luego criticidad
 * F2 ({@link #CRITICAL_ORDER}), luego distancia. El JFR (2026-10-07) atribuyo
 * el MSPT +48% a parks del server thread esperando sincronamente futures de
 * chunks que nuestra cola servia tarde (sin CPU extra, sin bloqueos de
 * monitor). El nivel se CONGELA al encolar ({@link Entry}) porque muta con los
 * tickets y la PBQ exige clave estable. Telemetria nueva: {@code nivel=min..max
 * avg=} (spread de urgencia). Veredicto: A/B con criterios pre-registrados
 * (|delta| &lt; 10% = regresion eliminada; &gt;10% = parkar ADR 0012 en rate).</p>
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

    /**
     * [DELTA] 2026-10-21 - EL CORAZON (productor Y consumidor en uno).
     *
     * <p><b>EL PREMIO, MEDIDO</b>: el log del scheduler dio
     * {@code reanudados=6751 / completados=831} = <b>8,1 vueltas a la cola por chunk</b>.
     * Cada vuelta es: el future completa -&gt; callback -&gt; reencolar en la PBQ -&gt; despertar
     * al drain -&gt; reordenar por prioridad. O sea, <b>la puerta (1 reencolado por tick) y la
     * cola son el MISMO problema medido de dos formas</b>.</p>
     *
     * <p><b>EL FIX</b>: la tarea que termina su capa NO vuelve a la PBQ: vuelve al <b>set local
     * del propio drain</b> ({@code corazonReady}) =&gt; <b>0 vueltas a la cola</b>, y el drain la
     * vuelve a tomar en el acto (autorecursivo). Es la fusion literal de lo que pidio el
     * General: "el mailbox y el que manda en uno solo".</p>
     *
     * <p><b>POR QUE NO ROMPE NADA</b>: (a) el orden dentro del set local es FIFO = orden de
     * COMPLETION de los futures (la tarea que llevaba mas esperando continua antes: la
     * criticidad emerge del propio dato); (b) el drain sigue siendo UNO (una sola escritura
     * por celda, la barrera de capa de vanilla intacta); (c) <b>alternancia</b> local/cola por
     * ciclo =&gt; las admisiones nuevas nunca pasan hambre.</p>
     *
     * <p>Kill switch: {@code organellium.scheduler.corazon} (default OFF = el camino PBQ de
     * siempre, para el A/B).</p>
     */
    public static final boolean CORAZON =
            Boolean.getBoolean("organellium.scheduler.corazon");

    /** A - tamano maximo de ola: drainTo tras el take() de despertar.
     *  1 lock de PBQ por ola en vez de 1 por tarea. */
    private static final int BATCH = 64;

    /** E - presupuesto de admision por llamada en el server thread (2ms).
     *  Si `accept()` (solo enqueue) lo excede, la telemetria marca EXCEDIDO y el
     *  cap {@link #ADMIT_MAX_PER_CALL} acota el trabajo encolable por llamada. */
    private static final long ADMIT_BUDGET_NS = 2_000_000L;

    /**
     * [DELTA] 2026-10-20 - Cada cuanto el drain mira el HAND-OFF (el lote que deja el server
     * thread). Con el take() bloqueante, el drain solo despertaba por la PBQ; ahora el lote
     * nuevo llega por el hand-off => hay que polearlo. 5 ms: la admision suma <=5 ms de
     * latencia (la latencia medida es de 2-8 s: irrelevante) y el hilo despierta 200 veces/s.
     */
    private static final long POLL_MS = 5L;

    /** E - tope de tareas encoladas por accept() (limite constructivo del tick):
     *  el excedente queda en `deferredAdmission` (solo server thread) y se admite
     *  en la siguiente llamada. 4096 x ~100ns ~ 0.4ms < budget. */
    private static final int ADMIT_MAX_PER_CALL = 4096;

    /**
     * [DELTA] F1b.20: cap de tareas EN VUELO (admisiones sin completar). Patron `maxScheduled` de
     * C2ME. El General observo que el worldgen "tarda en arrancar y despues vuela" y sospecho
     * saturacion por demasiados chunks: medido, `cores_avg` llega a 10,3 de 12 y la tasa es
     * proporcional a los nucleos => pasado cierto punto, mas chunks en vuelo NO dan mas tasa, solo
     * contencion (ya medido antes: pool 6 vs 2 => las fases cuestan 1,53x mas con 6 hilos).
     * 0 = sin cap (comportamiento actual). Gate: `organellium.scheduler.maxInFlight`.
     */
    private static final int MAX_IN_FLIGHT =
            Math.max(0, Integer.getInteger("organellium.scheduler.maxInFlight", 0));

    /** F1.6.B - espera en cola (residencia Entry: take - enqueue). Buckets
     *  log2: 1..512ms, 1..16s, >16s -> p50/p99 por ventana sin almacenar.
     *  DEBE declararse ANTES de INSTANCE: el constructor new LongAdder[WAIT_BUCKETS]
     *  corre durante `new LayerScheduler()` y un WAIT_BUCKETS=0 = array muerto
     *  -> AIOOBE al drenar (bug F1.6.B 2026-10-07, mismo clase que el ORDER F1). */
    private static final long[] WAIT_EDGES_NS = {
            1_000_000L, 2_000_000L, 4_000_000L, 8_000_000L, 16_000_000L,
            32_000_000L, 64_000_000L, 128_000_000L, 256_000_000L, 512_000_000L,
            1_000_000_000L, 2_000_000_000L, 4_000_000_000L, 8_000_000_000L,
            16_000_000_000L };
    private static final int WAIT_BUCKETS = WAIT_EDGES_NS.length + 1;

    /** F1.6 (2026-10-07): elemento de cola con TODA la clave congelada al
     *  encolar. Motivo doble: (1) la PBQ exige clave estable - `holder.
     *  getQueueLevel()` muta con los tickets mientras la task espera, leerlo
     *  en vivo en el comparador corrompe el heap; (2) congelar tambien
     *  capa/cheb/x/z hace cada sift solo-int (antes cada comparacion llamaba
     *  `getCenter()`). La task vive en `task`. */
    private static final class Entry {
        final int level; // queueLevel del holder CENTER al encolar = urgencia
        final int layer;
        final int cheb;
        final int x;
        final int z;
        /** F1.6.B - sonda de espera en cola: nanos al encolar (residencia =
         *  take - este valor; el epitafio de ADR 0012 mide la cola, no la clave). */
        final long enqueuedAtNanos;
        final ChunkGenerationTask task;

        Entry(ChunkGenerationTask t) {
            ChunkPos p = t.getCenter().getPos();
            this.x = p.x;
            this.z = p.z;
            this.cheb = Math.max(Math.abs(p.x), Math.abs(p.z));
            this.layer = layerIndex(t);
            int lvl;
            try {
                lvl = t.getCenter().getQueueLevel();
            } catch (Throwable ignored) {
                lvl = 0; // holder liberado/estado raro: urgencia neutra
            }
            this.level = lvl;
            this.enqueuedAtNanos = System.nanoTime();
            this.task = t;
        }
    }

    /** Orden F1.6: (1) queueLevel ASC = urgencia del peticionario (la
     *  INFORMACION del protocolo vanilla q/ F1.4/F1.5 descartaron - JFR
     *  2026-10-07: el tick esperaba +16ms/tick chunks q/ nuestra cola servia
     *  tarde); (2) si CRITICAL_ORDER, capa ASC (F2); (3) distancia Chebyshev
     *  con desempate (x,z) = determinista.
     *  DEBE declararse ANTES de INSTANCE: los initializers de instancia corren
     *  durante `new LayerScheduler()` y un ORDER null = PBQ con orden natural
     *  -> ClassCastException (bug F1 2026-10-07). */
    private static final Comparator<Entry> ORDER = (a, b) -> {
        if (a.level != b.level) {
            return Integer.compare(a.level, b.level);
        }
        if (CRITICAL_ORDER && a.layer != b.layer) {
            return Integer.compare(a.layer, b.layer);
        }
        if (a.cheb != b.cheb) {
            return Integer.compare(a.cheb, b.cheb);
        }
        int cx = Integer.compare(a.x, b.x);
        return cx != 0 ? cx : Integer.compare(a.z, b.z);
    };

    /** Capa actual de la task (null = nunca arranco -> EMPTY = -1 = primero). */
    private static int layerIndex(ChunkGenerationTask t) {
        net.minecraft.world.level.chunk.status.ChunkStatus s = t.scheduledStatus;
        return s == null ? -1 : s.getIndex();
    }

    private static final LayerScheduler INSTANCE = new LayerScheduler();

    public static LayerScheduler getInstance() {
        return INSTANCE;
    }

    private final PriorityBlockingQueue<Entry> queue =
            new PriorityBlockingQueue<>(256, ORDER);
    /**
     * [DELTA] 2026-10-21 - EL CORAZON: las tareas que TERMINARON su capa (su future completo)
     * esperan aqui, en el set local del drain. NO pasan por la PBQ =&gt; sin vuelta a la cola.
     * FIFO = orden de completacion (la que llevaba mas esperando continua antes).
     */
    private final java.util.concurrent.LinkedBlockingQueue<Entry> corazonReady =
            new java.util.concurrent.LinkedBlockingQueue<>();
    /** Reanudaciones que fueron por el set local (el Corazon) y no por la PBQ. */
    public final LongAdder corazonResumes = new LongAdder();
    private final AtomicBoolean threadStarted = new AtomicBoolean();
    private final AtomicInteger epoch = new AtomicInteger();
    /** Identidad del ChunkMap dueño: cambio de mundo -> purga (epoca nueva). */
    private volatile Object lastMap;

    /**
     * [DELTA] 2026-10-20 - EL HAND-OFF (la puerta que se abre sola).
     *
     * <p><b>EL PROBLEMA MEDIDO</b>: el A/B formal del scheduler (3+3, radio 22, ledger
     * 2026-10-20) dio <b>p50 de la latencia server-side -29,3%</b> (la primera mejora de
     * latencia del proyecto) PERO <b>MSPT x4</b> (7,9 -> 31,4 ms) y el trabajo de fase +36%.
     * El MSPT x4 tenia una causa CONCRETA: la admision (insertar cada tarea en la PBQ y
     * decidir el diferido) la pagaba <b>el server thread</b>, dentro del tick
     * ({@code ChunkMap.runGenerationTasks} -> {@code LayerScheduler.accept}). El General lo
     * resumio bien: "el productor manda 1 chunk a la vez, en tiempos lentisimos".</p>
     *
     * <p><b>EL FIX</b>: el server thread YA NO encola. Solo deja el lote y vuelve
     * (O(1), sin tocar la PBQ); <b>el hilo del scheduler</b> hace la admision (la PBQ, el
     * presupuesto de 2 ms, el tope de vuelo y el diferido) => el tick del servidor deja de
     * pagar el worldgen.</p>
     *
     * <p><b>POR QUE NO ROMPE NADA</b>: el lote se entrega tal cual (mismo orden, mismos
     * objetos); la unica diferencia es <b>QUE</b> hilo lo encola. El dren sigue siendo UNO (la
     * barrera de capa de vanilla y la regla de una sola escritura por celda se mantienen).</p>
     */
    private final java.util.concurrent.ConcurrentLinkedQueue<java.util.List<ChunkGenerationTask>> handoff =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Cuantas tareas quedaron diferidas (lo ONLY el drain lo toca; esto es solo el contador). */
    private final AtomicInteger deferredCount = new AtomicInteger();

    // Telemetria (regla 14: visible, no a ciegas).
    public final LongAdder submitted = new LongAdder();
    public final LongAdder resumes = new LongAdder();
    public final LongAdder completed = new LongAdder();
    public final LongAdder failures = new LongAdder();
    /** A - olas despachadas y tareas extraidas fuera del take() inicial. */
    private final LongAdder waves = new LongAdder();
    private final LongAdder waveTasks = new LongAdder();
    /** Sonda: nanos DENTRO de runUntilWait (drain ocupado vs ventana). */
    private final LongAdder busyNanos = new LongAdder();
    /** E - coste de accept() en el server thread (llamadas/tareas/nanos/max). */
    private final LongAdder admitCalls = new LongAdder();
    private final LongAdder admitTasks = new LongAdder();
    private final LongAdder admitNanos = new LongAdder();
    private final AtomicInteger admitMaxWindowNs = new AtomicInteger();
    /** Snapshots para deltas de ventana en maybeTelemetry. */
    private long prevBusyNanos;
    private long prevAdmitCalls;
    private long prevAdmitNanos;
    private volatile long lastFailLogNanos;
    private volatile long lastTelemetryNanos;
    /** F1.6 - spread del queueLevel al encolar (validacion de urgencia). */
    private final LongAdder levelSum = new LongAdder();
    private final LongAdder levelCount = new LongAdder();
    private final AtomicInteger levelMin = new AtomicInteger(Integer.MAX_VALUE);
    private final AtomicInteger levelMax = new AtomicInteger(Integer.MIN_VALUE);
    private long prevLevelSum;
    private long prevLevelCount;
    /** F1.6.B - espera en cola. */
    private final LongAdder[] waitBuckets;
    private final LongAdder waitSum = new LongAdder();
    private final LongAdder waitCount = new LongAdder();
    private final AtomicLong waitMaxNs = new AtomicLong();
    private final long[] prevWaitBuckets;
    private long prevWaitSum;
    private long prevWaitCount;
    /** E - excedente de admision diferido al proximo tick (solo server thread:
     *  accept() unico escritor, llamado desde runGenerationTasks = server thread). */
    private final java.util.ArrayList<ChunkGenerationTask> deferredAdmission =
            new java.util.ArrayList<>();

    private LayerScheduler() {
        this.waitBuckets = new LongAdder[WAIT_BUCKETS];
        this.prevWaitBuckets = new long[WAIT_BUCKETS];
        for (int i = 0; i < WAIT_BUCKETS; i++) {
            this.waitBuckets[i] = new LongAdder();
        }
    }

    /** F1.6.B - registra la residencia en cola de una tarea al drenarse. */
    private void recordWait(long ns) {
        waitCount.increment();
        waitSum.add(ns);
        int b = WAIT_BUCKETS - 1;
        for (int i = 0; i < WAIT_EDGES_NS.length; i++) {
            if (ns <= WAIT_EDGES_NS[i]) {
                b = i;
                break;
            }
        }
        waitBuckets[b].increment();
        long prev;
        while (ns > (prev = waitMaxNs.get()) && !waitMaxNs.compareAndSet(prev, ns)) {
            // CAS max
        }
    }

    private static long bucketUpperMs(int i) {
        return i < WAIT_EDGES_NS.length ? WAIT_EDGES_NS[i] / 1_000_000L : 16_000L;
    }

    /**
     * Entrada desde runGenerationTasks (server thread). Si el ChunkMap dueño
     * cambio (mundo nuevo/cierre), purga la cola y avanza la epoca: el drain
     * descarta tareas de epocas viejas al tomarlas.
     *
     * <p><b>E - presupuesto</b>: el coste de la llamada se mide; el enqueue se
     * CORTA al presupuesto {@link #ADMIT_BUDGET_NS} (chequeo cada 16 adds ->
     * overshoot acotado a ~16 tareas) y el excedente se difiere al siguiente
     * tick (misma garantia de progreso: lo diferido se admite PRIMERO en la
     * proxima llamada, FIFO; ademas existe el cap de {@link #ADMIT_MAX_PER_CALL}
     * como limite constructivo). Smoke 2026-10-07: un pico real de 15.4ms en una
     * sola llamada (PBQ en contencion con el drain durante el flood) = la
     * evidencia de que el corte por tiempo importa.</p>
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
        if (pending.isEmpty() && deferredCount.get() == 0 && handoff.isEmpty()) {
            return;
        }
        long t0 = System.nanoTime();
        // [DELTA] 2026-10-20 - HAND-OFF: aqui NO se encola nada. El server thread deja el
        // lote y vuelve (O(1)); el drain hace la admision (PBQ + presupuesto + tope). Antes
        // este metodo insertaba tarea por tarea en la PBQ DENTRO del tick => MSPT x4 (medido).
        if (!pending.isEmpty()) {
            handoff.offer(pending);
        }
        long dt = System.nanoTime() - t0;
        admitCalls.increment();
        admitTasks.add(pending.size());
        admitNanos.add(dt);
        int prevMax;
        int dtInt = dt > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) dt;
        while (dtInt > (prevMax = admitMaxWindowNs.get())
                && !admitMaxWindowNs.compareAndSet(prevMax, dtInt)) {
            // reintento CAS
        }
        if (!pending.isEmpty() || deferredCount.get() > 0) {
            ensureThread();
        }
    }

    /**
     * [DELTA] 2026-10-20 - LA ADMISION, ahora en el hilo del drain (no en el tick).
     *
     * <p>Es exactamente la logica que antes vivia dentro de {@link #accept}: el diferido del
     * tick anterior primero (FIFO), luego el lote nuevo, con el presupuesto de 2 ms, el tope
     * de vuelo y el tope por llamada. Lo unico que cambio es el hilo: aqui corre en
     * {@code organellium-sched}, no en el server thread.</p>
     */
    private void drainHandoff(int myEpoch) {
        admittedThisCall = 0;
        long budgetEnd = System.nanoTime() + ADMIT_BUDGET_NS;
        // 1) Lo diferido de antes (FIFO: no retrasar lo ya prometido).
        int di = 0;
        for (; di < deferredAdmission.size(); di++) {
            if ((di & 15) == 0 && System.nanoTime() > budgetEnd) {
                break;
            }
            if (MAX_IN_FLIGHT > 0 && submitted.sum() - completed.sum() >= MAX_IN_FLIGHT) {
                break;
            }
            enqueue(deferredAdmission.get(di));
            submitted.increment();
        }
        if (di > 0) {
            deferredAdmission.subList(0, di).clear();
            deferredCount.set(deferredAdmission.size());
        }
        // 2) Los lotes nuevos que entrego el server thread.
        java.util.List<ChunkGenerationTask> batch;
        while ((batch = handoff.poll()) != null) {
            if (epoch.get() != myEpoch) {
                // Mundo nuevo: las tareas de la epoca vieja se descartan (y sueltan sus claims).
                for (ChunkGenerationTask t : batch) {
                    releaseClaims(t);
                }
                continue;
            }
            int pi = 0;
            for (; pi < batch.size(); pi++) {
                if (admittedThisCall >= ADMIT_MAX_PER_CALL) {
                    break;
                }
                if ((pi & 15) == 0 && System.nanoTime() > budgetEnd) {
                    break;
                }
                if (MAX_IN_FLIGHT > 0 && submitted.sum() - completed.sum() >= MAX_IN_FLIGHT) {
                    break;
                }
                enqueue(batch.get(pi));
                submitted.increment();
                admittedThisCall++;
            }
            if (pi < batch.size()) {
                // El excedente queda diferido (conserva el orden de llegada).
                deferredAdmission.addAll(batch.subList(pi, batch.size()));
                deferredCount.set(deferredAdmission.size());
            }
        }
    }

    /** Tareas admitidas en esta llamada de admision (tope por llamada). */
    private int admittedThisCall;

    /** Encola en la PBQ con la clave congelada (solo accept) + sonda de nivel. */
    private void enqueue(ChunkGenerationTask task) {
        Entry e = new Entry(task);
        queue.add(e);
        statsLevel(e);
    }

    /** Reanudacion encadenada (future de capa, cualquier hilo) -> PBQ.
     *  [F1.6.B: el CARRIL FRESCO (FIFO aparte) produjo DEADLOCK en pregen -
     *  26962 reanudaciones drenadas, luego futures que nunca completan, drain
     *  al 0, sub=4158<4225 (claims retenidos), fallos=0; REVERTIDO 2026-10-07
     *  sin thread dump (JVM matado antes) - ver ledger F1.6.B + PARK ADR 0012.] */
    private void resubmit(ChunkGenerationTask task) {
        resumes.increment();
        // [DELTA] 2026-10-21 - EL CORAZON: la continuacion NO vuelve a la PBQ, vuelve al set
        // local del propio drain (0 vueltas a la cola). El camino viejo (PBQ) queda para el A/B.
        if (CORAZON) {
            corazonResumes.increment();
            corazonReady.add(new Entry(task));
            return;
        }
        enqueue(task);
    }

    /** Sonda de spread de nivel (ambos carriles). */
    private void statsLevel(Entry e) {
        levelCount.increment();
        levelSum.add(e.level);
        int prev;
        while (e.level < (prev = levelMin.get()) && !levelMin.compareAndSet(prev, e.level)) {
            // CAS min
        }
        while (e.level > (prev = levelMax.get()) && !levelMax.compareAndSet(prev, e.level)) {
            // CAS max
        }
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
        LOGGER.info("[LayerSched] hilo organellium-sched arrancado (orden=queueLevel+distancia{})",
                CRITICAL_ORDER ? "+criticidad (F2)" : "");
    }

    /**
     * Drain unico (equivalente al mailbox worldgen: UN hilo ejecuta la
     * bookkeeping de capas; las fases se desvian al pool via motor.enabled).
     *
     * <p><b>A - ola</b>: el take() solo despierta; despues {@code drainTo}
     * extrae hasta {@link #BATCH} tareas en orden de prioridad y se corren de
     * una sentada (1 lock de PBQ por ola). La sonda busy/ventana de
     * maybeTelemetry dice si este drain es el cuello (ocupado ~ ventana) o si
     * esta sin insumo (ocupado &lt;&lt; ventana = dependencias/orden).</p>
     */
    private void drainLoop() {
        int myEpoch = epoch.get();
        try {
            drainLoopBody(myEpoch);
        } finally {
            // [FIX ROBUSTEZ] El flag DEBE soltarse al salir del bucle, por CUALQUIER camino.
            // El `setUncaughtExceptionHandler` (arriba) solo cubre la muerte por excepcion NO
            // capturada: la salida por `InterruptedException` del cuerpo es un `return` NORMAL, no
            // dispara el handler, y dejaba `threadStarted = true` PARA SIEMPRE => `ensureThread`
            // no volvia a arrancar el drain => worldgen CONGELADO, sin un solo error en el log.
            // Es el mismo bug que FastChunkGen arreglo con un `finally` ("an exception doesn't
            // permanently freeze chunk loading"). (￣ε￣＠)
            threadStarted.set(false);
        }
    }

    /**
     * Cuerpo del drain. Separado para poder soltar {@code threadStarted} en un {@code finally}:
     * el bucle sale por dos caminos (interrupcion y excepcion no capturada) y ambos tienen que
     * dejar el scheduler re-arrancable.
     */
    private void drainLoopBody(int myEpoch) {
        while (true) {
            java.util.ArrayList<Entry> wave = new java.util.ArrayList<>(BATCH);
            // (1) EL CORAZON (2026-10-21): las continuaciones que YA TERMINARON su capa.
            // Van PRIMERO y SIN ESPERAR: son el camino critico (el chunk ya esta en vuelo).
            corazonReady.drainTo(wave, BATCH);
            // (2) Las admisiones nuevas: se recogen en el MISMO ciclo (no pasan hambre) y
            // NUNCA se espera por ellas si ya hay trabajo (el drain no duerme con trabajo).
            int space = BATCH - wave.size();
            if (space > 0) {
                Entry first = null;
                try {
                    if (wave.isEmpty()) {
                        // [DELTA] 2026-10-20 - POLL en vez de TAKE (por el hand-off).
                        // Antes el drain se dormia en `queue.take()` y solo despertaba cuando la PBQ
                        // tenia algo. Con el hand-off, el lote nuevo lo deja el SERVER THREAD (que no
                        // puede tocar la PBQ: eso es justo lo que evita el MSPT x4) => el drain tiene
                        // que POLLEAR el hand-off cada POLL_MS para pickedarlo.
                        // El coste: un despertar cada 5 ms (nada) y <=5 ms de latencia extra en la
                        // admision (la latencia que medimos es de 2-8 s: irrelevante).
                        //
                        // [DELTA] 2026-10-21 - **EL BUG QUE MATO LA PRIMERA VERSION**: la espera
                        // por la PBQ era a Ciegas: si la PBQ estaba vacia y el SET LOCAL tenia
                        // trabajo, el drain se quedaba dormido en `poll` y NUNCA servia las
                        // continuaciones => el chunk se quedaba en `empty=ok, full=PENDING` y el
                        // server thread esperaba para siempre (ATASCO: 9 en la corrida B del
                        // A/B `corazon_cap6`, y el pregen abortado sin progreso a los 92 s).
                        // El arreglo: la espera DESPIERTA si llega trabajo local.
                        while (true) {
                            drainHandoff(myEpoch);
                            first = queue.poll(POLL_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
                            if (first != null) {
                                break;
                            }
                            if (!corazonReady.isEmpty()) {
                                // Llego trabajo al CORAZON: cortamos la espera (lo servimos ya).
                                break;
                            }
                        }
                    } else {
                        // Ya hay trabajo local: la admision nueva NO se espera (no bloqueamos).
                        drainHandoff(myEpoch);
                        first = queue.poll();
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (first != null) {
                    wave.add(first);
                }
                queue.drainTo(wave, space);
            } else {
                // La ola local esta llena: no hay hueco para la cola (esta no pasa hambre:
                // el proximo ciclo la sirve, y el set local se vacia al correr sus tareas).
                drainHandoff(myEpoch);
            }
            if (wave.isEmpty()) {
                continue;
            }
            waves.increment();
            waveTasks.add(wave.size());
            for (int i = 0; i < wave.size(); i++) {
                if (epoch.get() != myEpoch) {
                    // Mundo nuevo (o shutdown): descartar tareas de la epoca vieja.
                    break;
                }
                recordWait(System.nanoTime() - wave.get(i).enqueuedAtNanos);
                runOne(wave.get(i).task, myEpoch);
            }
            maybeTelemetry();
        }
    }

    /** Ciclo de una tarea + sonda de ocupacion del drain. */
    private void runOne(ChunkGenerationTask task, int myEpoch) {
        if (epoch.get() != myEpoch) {
            // [DELTA] 2026-10-20: MUNDO NUEVO => la tarea se descarta. Sus CLAIMS (los holders
            // que la tarea reservo al crearse) hay que SOLTARLOS: si no, `generationRefCount`
            // queda > 0 para siempre => los chunks no se pueden descargar => `processUnloads`
            // no drena => el server thread se queda en la cadena de descarga (medido: 87 s de
            // atasco con el chunk ya FULL, watchdog `FUTURO HUERFANO`).
            releaseClaims(task);
            return;
        }
        long t0 = System.nanoTime();
        try {
            java.util.concurrent.CompletableFuture<?> f = task.runUntilWait();
            if (f == null) {
                completed.increment();
            } else {
                // [DELTA] 2026-10-20 - `whenComplete` Y NO `thenRun` (LECCION MEDIDA).
                //
                // `thenRun` SOLO se ejecuta si el future completa NORMALMENTE. Cuando una tarea
                // se cancela, vanilla falla los futures del holder para los status vieux
                // (`failAndClearPendingFuturesBetween`) => el future en el que la tarea esta
                // parkada completa **con EXCEPCION** => `thenRun` NO corre => la tarea se
                // pierde para siempre => **nadie la reanuda => `releaseClaim` nunca se llama**
                // => `generationRefCount` huerfano => los chunks no se descargan =>
                // `processUnloads` gira y el server thread no tickea.
                //
                // EVIDENCIA (2026-10-20, corrida con el scheduler): el watchdog del proyecto
                // atrapo el atasco ABIERTO con este veredicto:
                //   [Watchdog] ATASCO: server thread esperando 81226ms el chunk (0,-1) status=full
                //             | server-thread=RUNNABLE <- ChunkMap#lambda$scheduleUnload$12
                //   [Watchdog]   holder [0,-1]: ... minecraft:full=ok   (el chunk ESTA listo)
                //   [Watchdog]   tareas: created=3502 alive=13 | fase[... cancelada=13] encoladas=0
                //   [Watchdog]   VEREDICTO: FUTURO HUERFANO: no hay nadie trabajando ni nada encolado
                // => 13 tareas VIVAS y todas CANCELADAS = claims huerfanos.
                //
                // `whenComplete` corre en los DOS casos (normal y excepcional) => la tarea
                // siempre vuelve al drain => `runUntilWait` ve `markedForCancellation` y
                // ejecuta el `releaseClaim` de vanilla.
                f.whenComplete((r, error) -> resubmit(task));
            }
        } catch (Throwable ex) {
            failures.increment();
            long now = System.nanoTime();
            if (now - lastFailLogNanos > 5_000_000_000L) {
                lastFailLogNanos = now;
                LOGGER.error("[LayerSched] runUntilWait fallo ({} veces): {}",
                        failures.sum(), ex.toString());
            }
        } finally {
            busyNanos.add(System.nanoTime() - t0);
        }
    }

    /**
     * [DELTA] 2026-10-20: suelta los claims de una tarea DESCARTADA (mundo nuevo).
     *
     * <p>La idempotencia la aporta el guard del mixin (`ChunkGenerationTaskMixin`): el primer
     * `releaseClaim` que llega libera, los siguientes son no-op. Por eso aqui NO se pre-toma el
     * guard (si se pre-tomara, el mixin cancelaria nuestra propia liberacion).</p>
     */
    private void releaseClaims(ChunkGenerationTask task) {
        try {
            task.releaseClaim();
        } catch (Throwable ex) {
            LOGGER.warn("[LayerSched] no se pudo soltar el claim de la tarea: {}", ex.toString());
        }
    }

    /** Invalida las tareas encoladas de una epoca anterior (mundo nuevo). */
    private void newEpoch() {
        epoch.incrementAndGet();
        queue.clear();
        // [DELTA] 2026-10-21 - EL CORAZON: el set local tambien se purga (y sus claims se
        // sueltan): si no, las tareas de la epoca vieja quedarian reclamando holders.
        java.util.ArrayList<Entry> local = new java.util.ArrayList<>();
        corazonReady.drainTo(local);
        for (int i = 0; i < local.size(); i++) {
            releaseClaims(local.get(i).task);
        }
        deferredAdmission.clear();
        deferredCount.set(0);
        // El handoff lo purga el drain (cada lote se revisa contra la epoca al recogerlo).
        // El hilo drain sigue vivo (chequea epoca en cada ciclo); NO se resetea
        // threadStarted aqui - solo el handler de muerte lo limpia.
    }

    private void maybeTelemetry() {
        long now = System.nanoTime();
        long window = now - lastTelemetryNanos;
        if (window < 10_000_000_000L) {
            return;
        }
        lastTelemetryNanos = now;
        // A - olas: tareas por ola promedio de la ventana.
        long w = waves.sum();
        long wt = waveTasks.sum();
        // Sonda - drain ocupado (runUntilWait) vs ventana de 10s.
        long busy = busyNanos.sum();
        long busyDelta = busy - prevBusyNanos;
        prevBusyNanos = busy;
        // E - coste de accept() en el tick: avg de la ventana + max de la ventana.
        long calls = admitCalls.sum();
        long callsDelta = calls - prevAdmitCalls;
        prevAdmitCalls = calls;
        long nanos = admitNanos.sum();
        long nanosDelta = nanos - prevAdmitNanos;
        prevAdmitNanos = nanos;
        long maxNs = admitMaxWindowNs.getAndSet(0);
        long avgUs = callsDelta > 0 ? (nanosDelta / callsDelta) / 1_000L : 0L;
        String budget = maxNs > ADMIT_BUDGET_NS ? "EXCEDIDO" : "ok";
        // F1.6 - spread del queueLevel encolado en la ventana (urgencia).
        long lc = levelCount.sum();
        long lcDelta = lc - prevLevelCount;
        prevLevelCount = lc;
        long ls = levelSum.sum();
        long lsDelta = ls - prevLevelSum;
        prevLevelSum = ls;
        String nivel;
        if (lcDelta > 0) {
            int lMin = levelMin.getAndSet(Integer.MAX_VALUE);
            int lMax = levelMax.getAndSet(Integer.MIN_VALUE);
            nivel = lMin + ".." + lMax + " avg=" + lsDelta / lcDelta;
        } else {
            nivel = "-";
        }
        // F1.6.B - espera en cola de la ventana (residencia; epitafio ADR 0012).
        long wc = waitCount.sum();
        long wcDelta = wc - prevWaitCount;
        prevWaitCount = wc;
        long ws = waitSum.sum();
        long wsDelta = ws - prevWaitSum;
        prevWaitSum = ws;
        long[] wb = new long[WAIT_BUCKETS];
        for (int i = 0; i < WAIT_BUCKETS; i++) {
            long s = waitBuckets[i].sum();
            wb[i] = s - prevWaitBuckets[i];
            prevWaitBuckets[i] = s;
        }
        long wMaxNs = waitMaxNs.getAndSet(0);
        String cola = "-";
        if (wcDelta > 0) {
            long avgMs = (wsDelta / wcDelta) / 1_000_000L;
            long p50T = wcDelta / 2;
            long p99T = wcDelta * 99 / 100;
            long acc = 0;
            long p50 = -1;
            long p99 = -1;
            for (int i = 0; i < WAIT_BUCKETS && (p50 < 0 || p99 < 0); i++) {
                acc += wb[i];
                if (p50 < 0 && acc >= p50T) {
                    p50 = bucketUpperMs(i);
                }
                if (p99 < 0 && acc >= p99T) {
                    p99 = bucketUpperMs(i);
                }
            }
            cola = "avg=" + avgMs + " p50<=" + p50 + " p99<=" + p99
                    + " max=" + wMaxNs / 1_000_000L + "ms";
        }
        LOGGER.info("[LayerSched] {} tandas={} tareasOla={} ocupado={}/{}s "
                        + "admision=avg {}us max {}us {} diferidas={} nivel={} esperaCola={} localPend={}",
                telemetry(), w, wt,
                String.format(java.util.Locale.ROOT, "%.1f", busyDelta / 1e9),
                String.format(java.util.Locale.ROOT, "%.0f", window / 1e9),
                avgUs, maxNs / 1_000L, budget, deferredAdmission.size(), nivel, cola,
                corazonReady.size());
    }

    public String telemetry() {
        return String.format(java.util.Locale.ROOT,
                "[LayerSched] encolados=%d submitidos=%d reanudados=%d (corazon=%d) completados=%d fallos=%d",
                queue.size(), submitted.sum(), resumes.sum(), corazonResumes.sum(),
                completed.sum(), failures.sum());
    }
}
