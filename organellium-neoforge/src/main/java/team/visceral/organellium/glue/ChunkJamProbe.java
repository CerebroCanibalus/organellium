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
 * <p><b>El embudo es UNICO</b>: todo el bloqueo del hilo server pasa por
 * {@code BlockableEventLoop.managedBlock} (verificado: solo 4 llamadores en vanilla --
 * {@code ServerChunkCache:159} getChunk, {@code ServerChunkCache:216} getChunkFuture,
 * {@code ChunkMap:427} isReadyForSaving, y los reloads de recursos). Un solo punto de
 * instrumentacion = la cola entera.
 *
 * <p><b>Lo que NO es</b>: no es un artefacto de polling. Se probo la hipotesis de que el
 * {@code parkNanos(100000)} fuera un piso de latencia y quedo <b>refutada</b>: {@code tell()}
 * hace {@code unpark} al encolar una tarea, y la finalizacion de un chunk SI encola una
 * ({@code ChunkMap:683} {@code thenAcceptAsync(..., mainThreadExecutor)}). La espera medida es
 * <b>dependencia genuina</b>.
 *
 * <p><b>Concurrencia</b>: solo lo toca el hilo server (un unico escritor) -> cero
 * sincronizacion. <b>Apagado por defecto</b>: {@code -Dorganellium.chunkjam.enabled=true}; con
 * el flag en false el JIT pliega {@link #ENABLED} y el costo es cero.
 */
public final class ChunkJamProbe {

    /** Se lee UNA vez: el JIT lo pliega a constante -> costo cero cuando esta apagado. */
    private static final boolean ENABLED = Boolean.getBoolean("organellium.chunkjam.enabled");

    /** Un bloqueo por debajo de esto no se atribuye (no es un atasco, es ruido de handoff). */
    private static final long SITE_THRESHOLD_NANOS =
            Long.getLong("organellium.chunkjam.thresholdMs", 1L) * 1_000_000L;

    private static final int MAX_FRAMES = 10;
    private static final int MAX_SITES = 8;

    private static final StackWalker WALKER = StackWalker.getInstance();

    // --- estado: SOLO hilo server ---
    private static int depth;
    private static long outerStart;
    private static long nanosThisTick;
    private static long nanosTotal;
    private static long maxNanos;
    private static long calls;
    private static long stalls;

    /** sitio -> [llamadas, nanos] */
    private static final Map<String, long[]> SITES = new LinkedHashMap<>();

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
        if (depth++ == 0) {
            outerStart = System.nanoTime();
        }
    }

    /** Sale de un {@code managedBlock}. */
    public static void exit() {
        if (!ENABLED) {
            return;
        }
        if (--depth > 0) {
            return;
        }
        long elapsed = System.nanoTime() - outerStart;
        nanosThisTick += elapsed;
        nanosTotal += elapsed;
        calls++;
        if (elapsed > maxNanos) {
            maxNanos = elapsed;
        }
        if (elapsed >= SITE_THRESHOLD_NANOS) {
            stalls++;
            recordSite(elapsed);
        }
    }

    /**
     * Captura BARATA del sitio de un atasco real. Acotada ({@code limit(MAX_FRAMES)}) y solo
     * para bloqueos sobre el umbral (los reales son raros) -> no contamina la medicion.
     *
     * <p>Se descartan los frames propios y los del propio loop, asi que la atribucion NO depende
     * de cuantos frames meta haya (Mixin inyecta INLINE, pero eso no se asume).
     */
    private static void recordSite(long elapsed) {
        List<StackWalker.StackFrame> frames = WALKER.walk(s -> s.limit(MAX_FRAMES).toList());
        for (StackWalker.StackFrame f : frames) {
            String cls = f.getClassName();
            if (cls.startsWith("team.visceral.organellium")
                    || cls.startsWith("java.util.stream")
                    || cls.startsWith("java.lang.Thread")
                    || cls.equals("net.minecraft.util.thread.BlockableEventLoop")) {
                continue;
            }
            String site = cls.substring(cls.lastIndexOf('.') + 1) + "." + f.getMethodName();
            long[] slot = SITES.computeIfAbsent(site, k -> new long[2]);
            slot[0]++;
            slot[1] += elapsed;
            return;
        }
    }

    /** Nanos bloqueados en ESTE tick. Lo lee el harness antes de {@link #resetTick()}. */
    public static long nanosThisTick() {
        return nanosThisTick;
    }

    /**
     * Cierra el tick. Ademas sanea {@code depth}: si un {@code managedBlock} lanzo (p.ej. una
     * excepcion fatal via {@code throwIfFatalException}), el contador quedaria corrido para
     * siempre. Resetearlo por tick hace que el error se auto-cure.
     */
    public static void resetTick() {
        nanosThisTick = 0L;
        depth = 0;
    }

    /** Reporte acumulado de toda la corrida. {@code null} si la sonda esta apagada. */
    public static String report() {
        if (!ENABLED) {
            return null;
        }
        StringBuilder sb = new StringBuilder();
        // Locale.ROOT OBLIGATORIO: sin el, un sistema es_* escribe "12,3" y rompe el parser
        // del harness (landmine ya pagado en este proyecto).
        sb.append(String.format(Locale.ROOT,
                "[ChunkJam] bloqueo total=%.0fms en %d espera(s), max=%.1fms, atascos(>=%dms)=%d",
                nanosTotal / 1e6, calls, maxNanos / 1e6,
                SITE_THRESHOLD_NANOS / 1_000_000L, stalls));
        List<Map.Entry<String, long[]>> top = new ArrayList<>(SITES.entrySet());
        top.sort(Comparator.comparingLong((Map.Entry<String, long[]> e) -> e.getValue()[1]).reversed());
        for (int i = 0; i < Math.min(MAX_SITES, top.size()); i++) {
            Map.Entry<String, long[]> e = top.get(i);
            sb.append(String.format(Locale.ROOT, "%n   %8.1fms  x%-5d  %s",
                    e.getValue()[1] / 1e6, e.getValue()[0], e.getKey()));
        }
        if (top.isEmpty()) {
            sb.append(String.format(Locale.ROOT, "%n   (sin atascos sobre el umbral)"));
        }
        return sb.toString();
    }
}
