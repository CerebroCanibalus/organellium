// [DELTA] Lenin F0.2 - sonda de atascos del hilo server (2026-10-16).
package team.visceral.organellium.glue;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Mide DONDE y CUANTO se atasca el hilo server esperando chunks.
 *
 * <p><b>Por que existe</b>: el harness medía la cola como <code>p99 de MSPT</code>, y eso es el
 * instrumento EQUIVOCADO -- un cuantil a 400 ticks tiene CV 15.9%, asi que cualquier mejora es
 * indistinguible del ruido (de ahi el protocolo caro de 6x2000 ticks). Pero la cola <b>no es un
 * cuantil: es una ESPERA</b>, y una espera es una cantidad <b>acumulable</b> -> se mide entera en
 * una corrida corta.
 *
 * <p><b>El embudo es UNICO</b>: todo el bloqueo de un loop de tareas pasa por
 * {@code BlockableEventLoop.managedBlock}. Un solo punto de instrumentacion = la cola entera.
 *
 * <p><b>Lo que NO es</b>: no es un artefacto de polling. Se probo la hipotesis de que el
 * {@code parkNanos(100000)} fuera un piso de latencia y quedo <b>refutada</b>: {@code tell()}
 * hace {@code unpark} al encolar una tarea, y la finalizacion de un chunk SI encola una
 * ({@code ChunkMap:683} {@code thenAcceptAsync(..., mainThreadExecutor)}). La espera medida es
 * <b>dependencia genuina</b>.
 *
 * <h2>Hilos: por que el estado es POR HILO (medido, no supuesto)</h2>
 *
 * <p>La primera version tenia UN acumulador estatico, con este comentario:
 * <i>"solo lo toca el hilo server (un unico escritor) -> cero sincronizacion"</i>. <b>Era falso, y
 * el dato lo refuto:</b> la corrida reporto <b>21480ms bloqueados en una corrida de 400 ticks
 * (~20s de pared)</b> -- mas del 100% del tiempo transcurrido, que es IMPOSIBLE. La prueba de que
 * habia varios escritores vino en la propia lista de sitios: {@code SoundEngineExecutor.run},
 * un frame que <b>nunca</b> puede estar en el stack del server thread (el sound engine corre en su
 * propio {@code BlockableEventLoop}, en otro hilo, y pasa por el MISMO {@code managedBlock}).
 *
 * <p>Solucion: el estado vive en un {@link ThreadLocal}. Cada hilo acumula el suyo, la
 * contaminacion es estructuralmente imposible, y el harness lee <b>solo el del server</b>
 * (reportar/leer ocurre en el hilo server).
 *
 * <h2>Gate de sanidad: el instrumento NO puede mentir en silencio</h2>
 *
 * <p>{@code nanosTotal} es tiempo bloqueado y <b>tiene que ser menor o igual al tiempo de pared
 * transcurrido</b>. Si no lo es, el contador esta corrupto y {@link #report()} lo
 * <b>grita</b> (marca {@code INSTRUMENTO INVALIDO}) en vez de imprimir numeros plausibles. Es la
 * misma disciplina que el gate G1 del harness ({@code GRADIENTE OK / PLANO -> INSTRUMENTO
 * INVALIDO}): un instrumento de espera que pasa del 100% del wall time miente.
 *
 * <p><b>Apagado por defecto</b>: {@code -Dorganellium.chunkjam.enabled=true}; con el flag en false
 * el JIT pliega {@link #ENABLED} y el costo es cero.
 */
public final class ChunkJamProbe {

    /** Se lee UNA vez: el JIT lo pliega a constante -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.chunkjam.enabled");

    /** Un bloqueo por debajo de esto no se atribuye (no es un atasco, es ruido de handoff). */
    private static final long SITE_THRESHOLD_NANOS =
            Long.getLong("organellium.chunkjam.thresholdMs", 1L) * 1_000_000L;

    private static final int MAX_FRAMES = 12;
    private static final int MAX_SITES = 8;

    private static final StackWalker WALKER = StackWalker.getInstance();

    /** Estado de UN hilo. Sin sincronizacion: cada hilo toca solo el suyo. */
    private static final class State {
        int depth;
        long outerStart;
        long firstEnter;
        long lastExit;
        long nanosThisTick;
        long nanosTotal;
        long maxNanos;
        long calls;
        long stalls;
        /** sitio -> [llamadas, nanos]; LinkedHashMap para orden estable. */
        final Map<String, long[]> sites = new LinkedHashMap<>();

        // doRunTask DENTRO de un managedBlock = trabajo PRODUCTIVO mientras el loop espera.
        // ocioso = nanosTotal - taskNanosTotal. Sin esto, "bloqueado" mezcla reloj con trabajo.
        int taskDepth;
        long taskStart;
        long taskNanosTotal;
        long taskCalls;
    }

    private static final ThreadLocal<State> STATE = ThreadLocal.withInitial(State::new);

    private ChunkJamProbe() {
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** Entra a un {@code managedBlock}. Anidado: solo el EXTERIOR acumula (evita doble conteo). */
    public static void enter() {
        if (!ENABLED) {
            return;
        }
        State s = STATE.get();
        if (s.depth++ == 0) {
            long now = System.nanoTime();
            s.outerStart = now;
            if (s.firstEnter == 0L) {
                s.firstEnter = now;
            }
        }
    }

    /** Sale de un {@code managedBlock}. */
    public static void exit() {
        if (!ENABLED) {
            return;
        }
        State s = STATE.get();
        // GUARD (medido 2026-10-17): un exit() SIN enter() -- p.ej. si managedBlock lanzo --
        // dejaba `depth` en NEGATIVO. Y entonces el guard `--depth > 0` NO dispara, asi que el
        // bloque se acumulaba con un `outerStart` VIEJO: un tick reporto 2.5e9 ms (12632697% del
        // wall). El gate de sanidad lo cazo y lo marco INSTRUMENTO INVALIDO en vez de publicarlo.
        if (s.depth <= 0) {
            s.depth = 0;
            return;
        }
        if (--s.depth > 0) {
            return;
        }
        long elapsed = System.nanoTime() - s.outerStart;
        s.lastExit = System.nanoTime();
        s.nanosThisTick += elapsed;
        s.nanosTotal += elapsed;
        s.calls++;
        if (elapsed > s.maxNanos) {
            s.maxNanos = elapsed;
        }
        if (elapsed >= SITE_THRESHOLD_NANOS) {
            s.stalls++;
            recordSite(s, elapsed);
        }
    }

    /**
     * Entra a un {@code doRunTask} (ejecucion de UNA tarea del loop).
     *
     * <p>Solo cuenta si ocurre <b>dentro</b> de un {@code managedBlock} ({@code depth > 0}): asi
     * {@code ocioso = nanosTotal - taskNanosTotal} es exacto. Un task corrido por
     * {@code runAllTasks()} fuera del bloque no se resta (no esta en el total tampoco).
     */
    public static void taskEnter() {
        if (!ENABLED) {
            return;
        }
        State s = STATE.get();
        if (s.depth <= 0) {
            return;
        }
        if (s.taskDepth++ == 0) {
            s.taskStart = System.nanoTime();
        }
    }

    /** Sale de un {@code doRunTask}. */
    public static void taskExit() {
        if (!ENABLED) {
            return;
        }
        State s = STATE.get();
        if (s.depth <= 0 || s.taskDepth <= 0) {
            s.taskDepth = 0;
            return;
        }
        if (--s.taskDepth > 0) {
            return;
        }
        s.taskNanosTotal += System.nanoTime() - s.taskStart;
        s.taskCalls++;
    }

    /**
     * Mailbox de worldgen: cuantas tareas se encolaron y <b>como estaba la cola al llegar</b>.
     *
     * <p>Clave para distinguir <b>STARVED</b> de <b>SATURADO</b>:
     * <ul>
     *   <li>cola VACIA al llegar casi siempre -&gt; nadie encola -&gt; los workers estan
     *       <b>hambrientos</b>: el cuello esta AGUAS ARRIBA (dependencias/demanda), no en su
     *       velocidad. Es la firma del diagnostico E2 (&gt;99% de la vida de un chunk es ESPERA).</li>
     *   <li>cola LLENA al llegar -&gt; los workers estan <b>saturados</b>: el cuello es capacidad.</li>
     * </ul>
     *
     * <p>Se mide ocupacion y NO tiempo de espera a proposito: {@code tell()} mete en una
     * {@code StrictQueue} (cola de PRIORIDAD), asi que envolver la tarea con un timestamp daria
     * una correlacion FALSA -- la que se ejecuta no es la que se acaba de encolar.
     */
    // -----------------------------------------------------------------------------------------
    // Mailboxes: estado COMPARTIDO. El ThreadLocal de arriba es correcto para el hilo server e
    // INCORRECTO aca: los `pollTask` del sorter corren en los WORKER threads, y el reporte lee el
    // hilo server -> con estado por hilo veria un mailbox vacio. Por eso: mapa concurrente.
    // -----------------------------------------------------------------------------------------
    private static final class MbStat {
        final java.util.concurrent.atomic.LongAdder tells = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder emptyTells = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder sumOcc = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.AtomicLong maxOcc = new java.util.concurrent.atomic.AtomicLong();
        final java.util.concurrent.atomic.LongAdder polls = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder pollsRan = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder workNanos = new java.util.concurrent.atomic.LongAdder();
    }

    private static final java.util.concurrent.ConcurrentHashMap<String, MbStat> MAILBOX =
            new java.util.concurrent.ConcurrentHashMap<>();

    /** Nanos de arranque del poll EN CURSO (por hilo). */
    private static final ThreadLocal<Long> POLL_START = new ThreadLocal<>();

    private static MbStat stat(String name) {
        return MAILBOX.computeIfAbsent(name, k -> new MbStat());
    }

    /**
     * Mailbox: una tarea ENTRO a la cola, y <b>como estaba la cola al llegar</b>.
     *
     * <p>Ocupacion VACIA al llegar casi siempre -&gt; hambriento (el cuello esta aguas arriba).
     * Cola LLENA -&gt; saturado. Se mide ocupacion y NO tiempo de espera: {@code tell()} mete en
     * una {@code StrictQueue} (cola de PRIORIDAD), asi que la que se ejecuta no es la que se acaba
     * de encolar -- un timestamp por tarea daria una correlacion FALSA.
     */
    public static void mailboxTell(String name, int sizeBefore) {
        if (!ENABLED) {
            return;
        }
        MbStat s = stat(name);
        s.tells.increment();
        if (sizeBefore <= 0) {
            s.emptyTells.increment();
        }
        s.sumOcc.add(sizeBefore);
        s.maxOcc.accumulateAndGet(sizeBefore, Math::max);
    }

    /** HEAD de {@code pollTask}. */
    public static void mailboxPollEnter() {
        if (!ENABLED) {
            return;
        }
        POLL_START.set(System.nanoTime());
    }

    /**
     * RETURN de {@code pollTask}. {@code ran=false} significa que el mailbox estaba <b>VACIO</b>.
     *
     * <p>La cuenta que decide todo: <b>workNanos / pared</b> = "equivalentes de nucleo ocupados".
     * Con un pool de N hilos, si {@code workMs/wall ~ N} el pool esta ~100% ocupado (cuello =
     * CAPACIDAD); si {@code workMs/wall << N} con cola profunda, los workers estan ociosos y las
     * tareas encoladas NO estan listas (cuello = DEPENDENCIA).
     */
    public static void mailboxPollExit(String name, boolean ran) {
        if (!ENABLED) {
            return;
        }
        Long start = POLL_START.get();
        if (start == null) {
            return;
        }
        MbStat s = stat(name);
        s.polls.increment();
        if (ran) {
            s.pollsRan.increment();
            s.workNanos.add(System.nanoTime() - start);
        }
    }

    /** Bloque de reporte de mailboxes. Vacio si no hubo actividad. */
    private static String mailboxReport(long wallNanos) {
        if (MAILBOX.isEmpty()) {
            return "";
        }
        double wallMs = wallNanos / 1e6;
        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "%n   [mailbox] trabajo = equivalentes de nucleo ocupados (workMs/%s=%.0fms)",
                "pared", wallMs));
        MAILBOX.entrySet().stream()
                .sorted(Comparator.comparingLong(
                        (Map.Entry<String, MbStat> e) -> e.getValue().workNanos.sum()).reversed())
                .limit(MAX_SITES)
                .forEach(e -> {
                    MbStat s = e.getValue();
                    long n = s.tells.sum();
                    long p = s.polls.sum();
                    double workMs = s.workNanos.sum() / 1e6;
                    sb.append(String.format(Locale.ROOT,
                            "%n     %-22s tells=%-7d vacia=%.1f%% avg=%.0f max=%-5d | polls=%-7d ran=%.1f%% | work=%.0fms (%.2f nucleos)",
                            e.getKey(), n, n == 0 ? 0.0 : 100.0 * s.emptyTells.sum() / n,
                            n == 0 ? 0.0 : (double) s.sumOcc.sum() / n, s.maxOcc.get(),
                            p, p == 0 ? 0.0 : 100.0 * s.pollsRan.sum() / p,
                            workMs, wallMs == 0.0 ? 0.0 : workMs / wallMs));
                });
        return sb.toString();
    }

    /**
     * Captura BARATA del sitio de un atasco real. Acotada ({@code limit(MAX_FRAMES)}) y solo para
     * bloqueos sobre el umbral -> no contamina la medicion.
     *
     * <p><b>Se salta TODO frame cuyo metodo sea {@code managedBlock}.</b> No alcanza con excluir
     * {@code net.minecraft.util.thread.BlockableEventLoop}: la cadena real tiene overrides
     * ({@code MinecraftServer.managedBlock} -> {@code super}; el probe midio 16235ms atribuidos a
     * ESE eslabon intermedio, que no es el caller). Saltar por NOMBRE DE METODO cubre la cadena
     * entera sin enumerar clases.
     */
    private static void recordSite(State s, long elapsed) {
        List<StackWalker.StackFrame> frames = WALKER.walk(w -> w.limit(MAX_FRAMES).toList());
        for (StackWalker.StackFrame f : frames) {
            String cls = f.getClassName();
            String method = f.getMethodName();
            if (cls.startsWith("team.visceral.organellium")
                    || cls.startsWith("java.util.stream")
                    || cls.startsWith("java.lang.Thread")
                    || "managedBlock".equals(method)
                    // Mixin NO inlina: en vez de meter el cuerpo en managedBlock, genera un
                    // metodo HANDLER. Medido 2026-10-16: el sitio reportado era
                    // `BlockableEventLoop.handler$zeo000$organellium$chunkJamExit` -- o sea
                    // NOSOTROS MISMOS. Se CUANTO se bloquea, no DONDE. Estos dos filtros sacan
                    // tanto el handler como el metodo inyectado.
                    || method.contains("handler$")
                    || method.contains("organellium$")) {
                continue;
            }
            String site = cls.substring(cls.lastIndexOf('.') + 1) + "." + method;
            long[] slot = s.sites.computeIfAbsent(site, k -> new long[2]);
            slot[0]++;
            slot[1] += elapsed;
            return;
        }
    }

    /** Nanos bloqueados en ESTE tick (del hilo que llama). Lo lee el harness antes del reset. */
    public static long nanosThisTick() {
        return ENABLED ? STATE.get().nanosThisTick : 0L;
    }

    /**
     * Cierra el tick del hilo que llama. Ademas sanea {@code depth}: si un {@code managedBlock}
     * lanzo (p.ej. una excepcion fatal via {@code throwIfFatalException}), el contador quedaria
     * corrido para siempre. Resetearlo por tick hace que el error se auto-cure.
     */
    public static void resetTick() {
        if (!ENABLED) {
            return;
        }
        State s = STATE.get();
        s.nanosThisTick = 0L;
        s.depth = 0;
    }

    /**
     * Resetea TODO el estado de una corrida. Lo invoca el harness al ARMARSE
     * ({@code LiveBenchmark.start} y el armado del pregen en {@code BenchmarkAutoPilot}).
     *
     * <p><b>Por que hace falta</b>: {@code firstEnter} se fijaba en el primer {@code enter()}, que
     * en la practica es la <b>carga del mundo</b>. La corrida del 2026-10-16 reporto
     * {@code pared=28329ms} para 400 ticks = 70.8ms/tick -- pero los 400 ticks ocupan ~19.9s: los
     * 8.4s de diferencia eran la carga (un UNICO bloqueo de 7183ms). O sea el duty cycle 83.7%
     * mezclaba carga con medicion.
     *
     * <p>Desde aca, los totales miden SOLO lo que el harness mide.
     *
     * <p><b>SON DOS ESTADOS, no uno</b> (bug corregido 2026-10-17): el de bloqueo es
     * {@link ThreadLocal} y el de mailboxes es COMPARTIDO ({@link #MAILBOX}, porque los
     * {@code pollTask} corren en worker threads). Resetear solo el del hilo que llama dejaba los
     * mailboxes acumulando desde el arranque de la JVM: el panel mostraba, mezclado con la corrida,
     * TODO el worldgen previo -- el de la carga del mundo incluido. O sea <b>el "0.94 nucleos" del
     * modo {@code live} tambien estaba contaminado</b>, no solo el {@code pared} del pregen.
     *
     * <p><b>Carrera benigna</b> (declarada, no escondida): un {@code pollTask} que entro ANTES del
     * {@code clear()} y sale DESPUES vuelve a crear su entrada via {@link #stat(String)} -- esa
     * entrada queda con {@code polls > 0} y {@code tells == 0}. El reporte lo tolera (los
     * porcentajes se calculan con guarda de cero) y el sesgo dura lo que dura ese poll. Ademas el
     * reset corre en el hilo server mientras que los polls corren en workers, asi que el conjunto
     * de tareas en vuelo en ese instante es minimo (es el ARMADO, no mitad de corrida).
     */
    public static void reset() {
        if (!ENABLED) {
            return;
        }
        STATE.set(new State());
        MAILBOX.clear();
    }

    /** Reporte acumulado del hilo que llama. {@code null} si la sonda esta apagada. */
    public static String report() {
        if (!ENABLED) {
            return null;
        }
        State s = STATE.get();
        // Locale.ROOT OBLIGATORIO: sin el, un sistema es_* escribe "12,3" y rompe el parser
        // del harness (landmine ya pagado en este proyecto).
        long wall = s.firstEnter == 0L ? 0L : s.lastExit - s.firstEnter;
        // GATE DE SANIDAD: bloqueado <= pared. Si no, el contador esta corrupto y NO se reporta
        // como dato valido.
        String verdict;
        if (wall > 0L && s.nanosTotal > wall) {
            verdict = String.format(Locale.ROOT,
                    "  !! INSTRUMENTO INVALIDO: bloqueado %.0fms > pared %.0fms (%.0f%%)",
                    s.nanosTotal / 1e6, wall / 1e6, 100.0 * s.nanosTotal / wall);
        } else {
            verdict = String.format(Locale.ROOT, "  (pared %.0fms -> %.1f%% del tiempo bloqueado)",
                    wall / 1e6, wall == 0L ? 0.0 : 100.0 * s.nanosTotal / wall);
        }

        StringBuilder sb = new StringBuilder();
        sb.append(String.format(Locale.ROOT,
                "[ChunkJam] bloqueo total=%.0fms en %d espera(s), max=%.1fms, atascos(>=%dms)=%d",
                s.nanosTotal / 1e6, s.calls, s.maxNanos / 1e6,
                SITE_THRESHOLD_NANOS / 1_000_000L, s.stalls));
        sb.append('\n').append(verdict);

        // El desglose que separa RELOJ de TRABAJO. `waitUntilNextTick` == runAllTasks() +
        // managedBlock(() -> !haveTime()): es un HIBRIDO, y sin esta resta el total mezcla los dos.
        long busy = s.taskNanosTotal;
        long idle = Math.max(0L, s.nanosTotal - busy);
        double pctOf = s.nanosTotal == 0L ? 0.0 : 100.0;
        sb.append(String.format(Locale.ROOT,
                "%n   PRODUCTIVO %.0fms (%.1f%%) en %d tarea(s) | OCIOSO %.0fms (%.1f%%)",
                busy / 1e6, pctOf * busy / s.nanosTotal, s.taskCalls,
                idle / 1e6, pctOf * idle / s.nanosTotal));

        List<Map.Entry<String, long[]>> top = new ArrayList<>(s.sites.entrySet());
        top.sort(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[1]).reversed());
        for (int i = 0; i < Math.min(MAX_SITES, top.size()); i++) {
            Map.Entry<String, long[]> e = top.get(i);
            sb.append(String.format(Locale.ROOT, "%n   %8.1fms  x%-5d  %s",
                    e.getValue()[1] / 1e6, e.getValue()[0], e.getKey()));
        }
        if (top.isEmpty()) {
            sb.append(String.format(Locale.ROOT, "%n   (sin atascos sobre el umbral)"));
        }
        sb.append(mailboxReport(wall));
        return sb.toString();
    }
}
