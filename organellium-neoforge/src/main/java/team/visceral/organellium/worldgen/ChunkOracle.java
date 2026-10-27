// [DELTA] ORACULO (2026-10-17) - Module: neoforge
//
// Libro mayor de estados: contabilidad que TIENE que cerrar. Cada chunk de la ventana
// observada esta, en todo momento, en UN estado; la suma de los tiempos por estado es la
// residencia. `received->ready` (96% del e2e, 1551ms) deja de ser caja negra.
//
// POR QUE NO INFIERE: los instrumentos previos (ChunkJamProbe = libro del HILO; E2 =
// gaps entre eventos, con poblacion sospechosa) atribuyen por eliminacion. Esto OBSERVA
// el estado de cada chunk.
//
// DOS MECANICAS:
//  - CENSO por tick: clasifica cada chunk de la ventana. Es el libro que CIERRA (la suma
//    por estado ES la ventana). Granularidad de tick -> los tramos mas cortos son invisibles.
//  - EVENTOS (paso 2): hooks en `ChunkGenerationTask.runUntilWait` HEAD/RETURN. El RETURN
//    devuelve el `CompletableFuture` por el que la tarea quedo PARKADA. El HEAD marca que
//    volvio a ejecutar (RESUME). PARKADA refina CON_TRABAJO (parqueada = "tiene trabajo Y
//    ademas espera un future"), y su identidad (a que layer espera, cuantos futures
//    pendientes) sale del hook.
//
// LIMITES DECLARADOS EN EL REPORTE (no se esconden):
//  1. Censo = granularidad de tick: estados mas cortos que un tick son INVISIBLES.
//  2. La IDENTIDAD del esperado NO se resuelve al vecino concreto: no hay mapa future->holder.
//     Se reporta el STATUS del layer al parkear + el COUNT de futures pendientes como proxy.
//
// Default OFF: -Dorganellium.oracle.enabled=true

package team.visceral.organellium.worldgen;

import net.minecraft.server.level.ChunkGenerationTask;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import team.visceral.organellium.worldgen.mixin.server.ChunkGenerationTaskAccess;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

public final class ChunkOracle {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/ORACULO");

    /** Se lee UNA vez: el JIT lo pliega -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.oracle.enabled");

    /** Estados: excluyentes y (con el censo) exhaustivos. */
    private static final int SIN_HOLDER = 0;
    private static final int SIN_TAREA = 1;
    private static final int CON_TRABAJO = 2;
    private static final int HECHO = 3;
    private static final int PARKADA = 4;
    private static final int EN_COLA = 5;
    /**
     * CANCELADA (caveat 1 resuelto 2026-10-17, SIN hook nuevo): hay un park activo para su key
     * PERO el holder ya no tiene refs de generacion -> la tarea que lo parkeo murio (cancelacion o
     * downgrade de ticket) y el chunk quedo huerfano. Antes esto se contaba como PARKADA permanente.
     */
    private static final int CANCELADA = 6;
    private static final int NSTATES = 7;
    private static final String[] NAME =
            {"sin-holder", "SIN-TAREA", "CON-TRABAJO", "HECHO", "PARKADA", "EN-COLA", "CANCELADA"};

    private static volatile ChunkOracle INSTANCE;

    private final ServerLevel level;
    private final ChunkMap cm;
    private final List<ChunkPos> watch;
    private final Set<Long> watchSet = new HashSet<>();  // O(1): este chunk es de la ventana?
    private final int[] state;          // estado ACTUAL por indice (censo)
    private final long[] sinceNanos;    // desde cuando esta en ese estado
    private final long[][] acc;         // [estado][0]=nanos ; [1]=ticks
    private final int[] closed;         // chunks que llegaron a HECHO
    private long transitions;
    private long censuses;
    private long armedNanos;
    /** Ultimo volcado periodico (para el gate de 10 s). */
    private long lastReportMillis;

    // ---- ledger de EVENTOS (paso 2). Escrito por hilos de worldgen -> concurrente. ----
    /** chunkKey -> park actual (desde cuando + a que status espera). Presente <=> PARKADA. */
    private final ConcurrentHashMap<Long, Park> parkedSince = new ConcurrentHashMap<>();
    /**
     * DURACION DE PARQUEO por STATUS ESPERADO: el ranking de "donde se va la residencia, por arista".
     * La duracion de un park (resume - park) ES la latencia observada del future esperado -- no hace
     * falta timestamp de completado ni hook nuevo.
     */
    private final AtomicLongArray parkDurByStatus;
    private final AtomicIntegerArray parkDurCount;
    private final LongAdder parkEvents = new LongAdder();
    private final LongAdder resumedEvents = new LongAdder();
    private final LongAdder enColaEvents = new LongAdder();
    private final LongAdder parkPend0 = new LongAdder();
    private final LongAdder parkPend1 = new LongAdder();
    private final LongAdder parkPendN = new LongAdder();
    private final AtomicIntegerArray parkByLayer;   // historgrama por scheduledStatus.getIndex()
    private final AtomicIntegerArray parkByTarget;  // historgrama por targetStatus.getIndex()

    // ---- LIMITE 2 RESUELTO: registro future -> (pos, status) del holder que lo produjo ----
    // Lo llena el mixin en el RETURN de GenerationChunkHolder.applyStep (los futures que una tarea
    // puede llegar a esperar salen de ahi). Con esto, al parkear se NOMBRA el esperado: status,
    // anillo y si el esperado tiene trabajo en vuelo. Sin esto no se puede atribuir la espera.
    private final ConcurrentHashMap<CompletableFuture<?>, Await> awaitOf = new ConcurrentHashMap<>();
    private final AtomicIntegerArray awaitByStatus;
    private final AtomicIntegerArray awaitByRing;
    private final LongAdder awaitRefBusy = new LongAdder();
    private final LongAdder awaitRefIdle = new LongAdder();
    private final LongAdder awaitMiss = new LongAdder();
    private final LongAdder awaitOverflow = new LongAdder();
    /** Tope del registro de futures: por encima se dejan de registrar (memoria acotada). */
    private static final int MAX_AWAIT_REG = 200_000;
    /** 0..RINGS-1 anillos Chebyshev; lo que caiga mas lejos va al ultimo bucket. */
    private static final int RINGS = 17;

    /** (pos del holder esperado, indice de su ChunkStatus). */
    private record Await(long pos, int status) {
    }

    /** Un parkeo en curso: desde cuando y a que status espera (-1 = sin resolver). */
    private record Park(long since, int awaited) {
    }

    private ChunkOracle(ServerLevel level, List<ChunkPos> watch) {
        this.level = level;
        this.cm = level.getChunkSource().chunkMap;
        this.watch = watch;
        int n = watch.size();
        this.state = new int[n];
        this.sinceNanos = new long[n];
        this.acc = new long[NSTATES][2];
        this.closed = new int[n];
        for (ChunkPos p : watch) {
            watchSet.add(p.toLong());
        }
        int statuses = ChunkStatus.getStatusList().size();
        this.parkByLayer = new AtomicIntegerArray(statuses);
        this.parkByTarget = new AtomicIntegerArray(statuses);
        this.awaitByStatus = new AtomicIntegerArray(statuses);
        this.awaitByRing = new AtomicIntegerArray(RINGS);
        this.parkDurByStatus = new AtomicLongArray(statuses);
        this.parkDurCount = new AtomicIntegerArray(statuses);
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** Arma el libro sobre la ventana observada. Idempotente por corrida. */
    public static void arm(ServerLevel level, List<ChunkPos> watch) {
        if (!ENABLED) {
            return;
        }
        INSTANCE = new ChunkOracle(level, List.copyOf(watch));
        long now = System.nanoTime();
        INSTANCE.armedNanos = now;
        for (int i = 0; i < INSTANCE.state.length; i++) {
            INSTANCE.state[i] = classify(INSTANCE, watch.get(i));
            INSTANCE.sinceNanos[i] = now;
        }
        LOGGER.info("[ORACULO] armado: observando {} chunks (censo por tick + hooks runUntilWait)",
                watch.size());
    }

    /** Un censo: reclasifica y ACUMULA el tiempo en el estado anterior. Llamar una vez por tick. */
    public static void tick() {
        if (!ENABLED || INSTANCE == null) {
            return;
        }
        INSTANCE.census();
    }

    /**
     * Vuelca el libro mayor. Se llama en el DONE del pregen.
     *
     * <p>[DELTA] 2026-10-20 - NO se desarma: antes {@code INSTANCE = null} impedia que un
     * segundo volcado mostrara la evolucion, y (lo que mas importa) el censo solo se veia al
     * final. Si el cliente muere antes (un shader roto, un crash), el volcado final NUNCA
     * llegaba y el diagnostico se perdia entero. Ahora {@code report()} imprime el estado
     * actual y DEJA el oraculo armado, y {@link #reportPeriodic()} lo imprime cada N segundos
     * (para tener el censo aunque la corrida muera a mitad).</p>
     */
    public static void report() {
        if (!ENABLED || INSTANCE == null) {
            return;
        }
        for (String line : INSTANCE.build().split("\n")) {
            LOGGER.info(line);
        }
    }

    /** Cada cuanto se imprime el censo (ms). 10 s: suficiente para ver la evolucion. */
    private static final long PERIOD_MS = 10_000L;

    /** Volcado periodico (cada {@code PERIOD_MS}), sin desarmar: sobrevive a un crash. */
    public static void reportPeriodic() {
        if (!ENABLED || INSTANCE == null) {
            return;
        }
        long now = System.currentTimeMillis();
        if (now - INSTANCE.lastReportMillis < PERIOD_MS) {
            return;
        }
        INSTANCE.lastReportMillis = now;
        for (String line : INSTANCE.build().split("\n")) {
            LOGGER.info(line);
        }
    }

    // ---------------------------------------------------------------------
    // HOOKS (paso 2): llamados desde ChunkGenerationTaskMixin. Hilos de worldgen.
    // ---------------------------------------------------------------------

    /** HEAD de runUntilWait: la tarea volvio a ejecutar -> deja de estar PARKADA. */
    public static void resumed(ChunkGenerationTask task) {
        ChunkOracle o = INSTANCE;
        if (!ENABLED || o == null) {
            return;
        }
        o.enter(task);
    }

    /**
     * RETURN de runUntilWait: el future devuelto (o null) dice si quedo PARKADA.
     * null -> la tarea libero (HECHA/cancelada). Pendiente -> PARKADA (espera ESE future).
     * Ya hecho -> EN-COLA (carrera: el siguiente hop ya esta listo).
     */
    public static void parked(ChunkGenerationTask task, CompletableFuture<?> future, List<?> layer) {
        ChunkOracle o = INSTANCE;
        if (!ENABLED || o == null) {
            return;
        }
        o.exit(task, future, layer);
    }

    private void enter(ChunkGenerationTask task) {
        long key = posKey(task);
        if (!watchSet.contains(key)) {
            return;
        }
        Park p = parkedSince.remove(key);
        if (p == null) {
            return;
        }
        resumedEvents.increment();
        // DURACION DEL PARQUEO = la latencia OBSERVADA del future esperado (el park termina cuando
        // el future completa). Se atribuye al status esperado del park (el primero resoluble; si la
        // capa tenia varios, aproximacion DECLARADA).
        if (p.awaited() >= 0 && p.awaited() < parkDurByStatus.length()) {
            parkDurByStatus.addAndGet(p.awaited(), System.nanoTime() - p.since());
            parkDurCount.incrementAndGet(p.awaited());
        }
    }

    private void exit(ChunkGenerationTask task, CompletableFuture<?> future, List<?> layer) {
        long key = posKey(task);
        if (!watchSet.contains(key)) {
            return;
        }
        if (future != null && !future.isDone()) {
            // PARKADA: quedo esperando un future pendiente. Se resuelve PRIMERO a quien espera
            // (para poder atribuir la DURACION del parkeo a esa arista), y recien despues se registra.
            int awaited = -1;
            if (!parkedSince.containsKey(key)) {
                awaited = attributeAwaited(((ChunkGenerationTaskAccess) (Object) task).getPos(), layer);
            }
            if (parkedSince.putIfAbsent(key, new Park(System.nanoTime(), awaited)) == null) {
                parkEvents.increment();
                ChunkStatus st = ((ChunkGenerationTaskAccess) (Object) task).getScheduledStatus();
                ChunkStatus tg = ((ChunkGenerationTaskAccess) (Object) task).getTargetStatus();
                if (st != null) {
                    int i = st.getIndex();
                    if (i >= 0 && i < parkByLayer.length()) {
                        parkByLayer.incrementAndGet(i);
                    }
                }
                if (tg != null) {
                    int i = tg.getIndex();
                    if (i >= 0 && i < parkByTarget.length()) {
                        parkByTarget.incrementAndGet(i);
                    }
                }
                int pend = layer == null ? 0 : layer.size();
                if (pend <= 0) {
                    parkPend0.increment();
                } else if (pend == 1) {
                    parkPend1.increment();
                } else {
                    parkPendN.increment();
                }
            }
        } else if (future != null) {
            // EN-COLA: el future ya estaba hecho en el RETURN (carrera benigna).
            enColaEvents.increment();
            parkedSince.remove(key);
        } else {
            // null: la tarea libero (HECHA o cancelada) -> no puede quedar PARKADA.
            parkedSince.remove(key);
        }
    }

    /**
     * Resuelve, para los futures PENDIENTES de la capa, QUE holder y QUE status se esperan.
     * Es el output que decide: si el esperado tiene trabajo en vuelo -> servicio/orden; si no lo
     * tiene -> el trabajo no existe (demanda). Se agrega por status y por ANILLO Chebyshev.
     *
     * @return el status del PRIMER future resoluble (-1 si ninguno): es al que se le atribuye la
     *         duracion del parkeo.
     */
    private int attributeAwaited(ChunkPos parked, List<?> layer) {
        if (layer == null || layer.isEmpty()) {
            return -1;
        }
        int first = -1;
        for (Object o : layer) {
            if (!(o instanceof CompletableFuture<?> f) || f.isDone()) {
                continue;
            }
            Await a = awaitOf.get(f);
            if (a == null) {
                // El future no paso por applyStep (o no se registro): raro pero DECLARADO.
                awaitMiss.increment();
                continue;
            }
            if (first < 0) {
                first = a.status();
            }
            if (a.status() >= 0 && a.status() < awaitByStatus.length()) {
                awaitByStatus.incrementAndGet(a.status());
            }
            ChunkPos ap = new ChunkPos(a.pos());
            int ring = Math.max(Math.abs(ap.x - parked.x), Math.abs(ap.z - parked.z));
            awaitByRing.incrementAndGet(Math.min(ring, RINGS - 1));
            var h = cm.getUpdatingChunkIfPresent(a.pos());
            if (h != null && h.getGenerationRefCount() > 0) {
                awaitRefBusy.increment();
            } else {
                awaitRefIdle.increment();
            }
        }
        return first;
    }

    /**
     * Llamado por `MixinGenerationChunkHolderOracle` en el RETURN de `GenerationChunkHolder.applyStep`.
     * Los futures que una tarea puede llegar a esperar salen de ahi (los caminos: el paso corrio, o el
     * bump lo tenia otro -> getOrCreateFuture). SOLO observa.
     *
     * <p><b>OJO sesgo (corregido 2026-10-17)</b>: la primera version filtraba por `watchSet`, y eso
     * hacia IRRESOLUBLES los futures del anillo +8 (fuera de la ventana observada) -> el bloque
     * `ESPERADO` describia solo ~16% de los eventos y **sobre-representaba r0** (el propio chunk
     * siempre esta en la ventana; los vecinos no). Ahora se registra TODO (con tope de tamaño por
     * memoria) para que la atribucion no dependa de que el esperado caiga en la ventana.
     */
    public static void registerFuture(CompletableFuture<?> future, long holderPos, int statusIndex) {
        ChunkOracle o = INSTANCE;
        if (!ENABLED || o == null || future == null) {
            return;
        }
        if (o.awaitOf.size() >= MAX_AWAIT_REG) {
            o.awaitOverflow.increment();
            return;
        }
        o.awaitOf.put(future, new Await(holderPos, statusIndex));
    }

    private static long posKey(ChunkGenerationTask task) {
        return ((ChunkGenerationTaskAccess) (Object) task).getPos().toLong();
    }

    // ---------------------------------------------------------------------
    // CENSO
    // ---------------------------------------------------------------------

    private void census() {
        long now = System.nanoTime();
        censuses++;
        for (int i = 0; i < watch.size(); i++) {
            if (state[i] == HECHO) {
                continue;
            }
            int s = classify(this, watch.get(i));
            if (s != state[i]) {
                long dt = now - sinceNanos[i];
                acc[state[i]][0] += dt;
                acc[state[i]][1]++;
                if (s == HECHO) {
                    closed[i] = 1;
                    parkedSince.remove(watch.get(i).toLong());
                }
                state[i] = s;
                sinceNanos[i] = now;
                transitions++;
            }
        }
        // [DELTA] 2026-10-20: volcado periodico (cada 10 s). Antes el censo solo se veia en el
        // DONE del pregen: si el cliente moria antes (un shader roto, un crash), el
        // diagnostico entero se perdia. Con esto el censo queda en el log aunque la corrida
        // muera a mitad.
        reportPeriodic();
    }

    /**
     * Clasifica SIN mirar el grafo de tareas:
     * - sin holder                      -> SIN-HOLDER (todavia no hay demanda materializada)
     * - ya visible (FULL)               -> HECHO
     * - hay un park activo para su key  -> PARKADA   <- refinamiento (evento, paso 2)
     * - refCount == 0 y no hecho        -> SIN-TAREA  <- CANDIDATO (a): nadie pidio la tarea
     * - refCount > 0                    -> CON-TRABAJO <- CANDIDATO (b): hay trabajo/refs en vuelo
     */
    private static int classify(ChunkOracle o, ChunkPos p) {
        var holder = o.cm.getUpdatingChunkIfPresent(p.toLong());
        if (holder == null) {
            return SIN_HOLDER;
        }
        if (o.level.getChunkSource().getChunkNow(p.x, p.z) != null) {
            return HECHO;
        }
        if (o.parkedSince.containsKey(p.toLong())) {
            // Parkeado: si ADEMAS no tiene refs de generacion, la tarea que lo parkeo murio
            // (cancelacion o downgrade de ticket) -> CANCELADA. Caveat 1 resuelto SIN hook nuevo.
            return holder.getGenerationRefCount() > 0 ? PARKADA : CANCELADA;
        }
        return holder.getGenerationRefCount() > 0 ? CON_TRABAJO : SIN_TAREA;
    }

    private String build() {
        long now = System.nanoTime();
        // Cierra el tramo en curso de los abiertos: el ledger cubre hasta AHORA.
        for (int i = 0; i < watch.size(); i++) {
            if (state[i] != HECHO) {
                acc[state[i]][0] += now - sinceNanos[i];
                acc[state[i]][1]++;
                sinceNanos[i] = now;
            }
        }
        long total = 0L;
        for (int s = 0; s < NSTATES; s++) {
            total += acc[s][0];
        }
        int done = 0;
        for (int c : closed) {
            done += c;
        }
        double wallMs = (now - armedNanos) / 1e6;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "[ORACULO] libro mayor: %d chunks observados, %d cerrados (HECHO), %d censos, %d transiciones",
                watch.size(), done, censuses, transitions));
        sb.append(String.format(Locale.ROOT, "%n   ventana observada = %.0fms", wallMs));
        for (int s = 0; s < NSTATES; s++) {
            if (acc[s][0] == 0L && acc[s][1] == 0L) {
                continue;
            }
            sb.append(String.format(Locale.ROOT, "%n   %-13s %8.1fms  (%5.1f%%)  en %d tramo(s)  x%.1f ms/tramo",
                    NAME[s], acc[s][0] / 1e6, total == 0L ? 0.0 : 100.0 * acc[s][0] / total,
                    acc[s][1], acc[s][1] == 0L ? 0.0 : acc[s][0] / 1e6 / acc[s][1]));
        }
        // GATE: por construccion del censo la suma CIERRA (todo chunk esta en un estado).
        // EXCEPCION DECLARADA: EN-COLA es un estado SOLO-EVENTO (no lo produce el censo);
        // su tiempo NO entra en `acc` (ya esta contado como CON-TRABAJO por el censo).
        sb.append(String.format(Locale.ROOT,
                "%n   CIERRE: la suma por estado ES la ventana (censo, no inferencia)"
                        + "%n   LIMITE 1: estados mas cortos que un tick son INVISIBLES (censo = granularidad de tick)"));
        // ---- ledger de EVENTOS (paso 2) ----
        long pe = parkEvents.sum();
        long re = resumedEvents.sum();
        long enq = enColaEvents.sum();
        sb.append(String.format(Locale.ROOT,
                "%n   --- EVENTOS (runUntilWait HEAD/RETURN) ---"));
        sb.append(String.format(Locale.ROOT,
                "%n   PARKADA: %d evento(s); RESUME: %d; en vuelo ahora: %d; EN-COLA: %d",
                pe, re, parkedSince.size(), enq));
        if (pe > 0L) {
            sb.append(String.format(Locale.ROOT,
                    "%n   layer al parkear: %s", hist(parkByLayer, pe)));
            sb.append(String.format(Locale.ROOT,
                    "%n   target al parkear: %s", hist(parkByTarget, pe)));
            long p0 = parkPend0.sum();
            long p1 = parkPend1.sum();
            long pn = parkPendN.sum();
            sb.append(String.format(Locale.ROOT,
                    "%n   futures pendientes al parkear: 0=%.0f%%  1=%.0f%%  >1=%.0f%%",
                    100.0 * p0 / pe, 100.0 * p1 / pe, 100.0 * pn / pe));
        }
        // ---- LIMITE 2 RESUELTO: a QUIEN se espera (status + anillo + si el esperado tiene trabajo) ----
        long refBusy = awaitRefBusy.sum();
        long refIdle = awaitRefIdle.sum();
        long miss = awaitMiss.sum();
        if (refBusy + refIdle > 0L) {
            sb.append(String.format(Locale.ROOT, "%n   --- ESPERADO (via mixin de applyStep) ---"));
            sb.append(String.format(Locale.ROOT,
                    "%n   status esperado: %s", hist(awaitByStatus, refBusy + refIdle)));
            sb.append(String.format(Locale.ROOT,
                    "%n   anillo del esperado: %s", ringHist(refBusy + refIdle)));
            sb.append(String.format(Locale.ROOT,
                    "%n   el esperado TENIA trabajo: %.0f%% (sin trabajo: %.0f%%)  <- SERVICIO vs DEMANDA",
                    100.0 * refBusy / (refBusy + refIdle), 100.0 * refIdle / (refBusy + refIdle)));
        }
        // ---- EL RANKING: duracion del parqueo por status esperado (park -> resume) ----
        // Esto es la LATENCIA OBSERVADA de cada arista: el parqueo termina cuando el future completa.
        sb.append(String.format(Locale.ROOT, "%n   --- DURACION POR ARISTA (park -> resume) ---"));
        sb.append(String.format(Locale.ROOT,
                "%n   total por status esperado: %s", durHist()));
        if (miss > 0L) {
            sb.append(String.format(Locale.ROOT,
                    "%n   futures sin resolver a un holder: %d (sin registro: DECLARADO)", miss));
        }
        long over = awaitOverflow.sum();
        if (over > 0L) {
            sb.append(String.format(Locale.ROOT,
                    "%n   registro de futures LLENO: %d descartado(s) (tope %d)", over, MAX_AWAIT_REG));
        }
        return sb.toString();
    }

    /** top-3 del histograma por index de ChunkStatus. */
    private static String hist(AtomicIntegerArray arr, long total) {
        List<ChunkStatus> statuses = ChunkStatus.getStatusList();
        int best1 = -1, best2 = -1, best3 = -1;
        long v1 = 0, v2 = 0, v3 = 0;
        for (int i = 0; i < arr.length(); i++) {
            long v = arr.get(i);
            if (v > v1) {
                best3 = best2; v3 = v2;
                best2 = best1; v2 = v1;
                best1 = i; v1 = v;
            } else if (v > v2) {
                best3 = best2; v3 = v2;
                best2 = i; v2 = v;
            } else if (v > v3) {
                best3 = i; v3 = v;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(fmtCell(statuses, best1, v1, total));
        sb.append(fmtCell(statuses, best2, v2, total));
        sb.append(fmtCell(statuses, best3, v3, total));
        return sb.toString();
    }

    /** top-3 de anillos Chebyshev (mismo criterio que hist, sin nombres de status). */
    private String ringHist(long total) {
        int b1 = -1, b2 = -1, b3 = -1;
        long v1 = 0L, v2 = 0L, v3 = 0L;
        for (int r = 0; r < awaitByRing.length(); r++) {
            long v = awaitByRing.get(r);
            if (v > v1) {
                b3 = b2; v3 = v2;
                b2 = b1; v2 = v1;
                b1 = r; v1 = v;
            } else if (v > v2) {
                b3 = b2; v3 = v2;
                b2 = r; v2 = v;
            } else if (v > v3) {
                b3 = r; v3 = v;
            }
        }
        StringBuilder sb = new StringBuilder();
        if (b1 >= 0 && v1 > 0L) {
            sb.append(String.format(Locale.ROOT, "r%d=%d(%.0f%%) ", b1, v1, 100.0 * v1 / total));
        }
        if (b2 >= 0 && v2 > 0L) {
            sb.append(String.format(Locale.ROOT, "r%d=%d(%.0f%%) ", b2, v2, 100.0 * v2 / total));
        }
        if (b3 >= 0 && v3 > 0L) {
            sb.append(String.format(Locale.ROOT, "r%d=%d(%.0f%%) ", b3, v3, 100.0 * v3 / total));
        }
        return sb.toString();
    }

    /** top-3 de la DURACION DE PARQUEO por status esperado: nombre=total(xN, media). */
    private String durHist() {
        int b1 = -1, b2 = -1, b3 = -1;
        long v1 = 0L, v2 = 0L, v3 = 0L;
        for (int s = 0; s < parkDurByStatus.length(); s++) {
            long v = parkDurByStatus.get(s);
            if (v > v1) {
                b3 = b2; v3 = v2;
                b2 = b1; v2 = v1;
                b1 = s; v1 = v;
            } else if (v > v2) {
                b3 = b2; v3 = v2;
                b2 = s; v2 = v;
            } else if (v > v3) {
                b3 = s; v3 = v;
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append(durCell(b1, v1));
        sb.append(durCell(b2, v2));
        sb.append(durCell(b3, v3));
        return sb.toString();
    }

    private String durCell(int idx, long totalNanos) {
        if (idx < 0 || totalNanos <= 0L) {
            return "";
        }
        List<ChunkStatus> statuses = ChunkStatus.getStatusList();
        String name = idx < statuses.size() ? stripNs(statuses.get(idx).getName()) : ("#" + idx);
        int n = parkDurCount.get(idx);
        double meanMs = n == 0 ? 0.0 : totalNanos / 1e6 / n;
        return String.format(Locale.ROOT, "%s=%.0fms(x%d, media %.0fms) ",
                name, totalNanos / 1e6, n, meanMs);
    }

    private static String fmtCell(List<ChunkStatus> statuses, int idx, long v, long total) {
        if (idx < 0 || v == 0L) {
            return "";
        }
        String name = idx < statuses.size() ? stripNs(statuses.get(idx).getName()) : ("#" + idx);
        return String.format(Locale.ROOT, "%s=%d(%.0f%%) ", name, v, 100.0 * v / total);
    }

    private static String stripNs(String s) {
        int i = s.indexOf(':');
        return i < 0 ? s : s.substring(i + 1);
    }
}
