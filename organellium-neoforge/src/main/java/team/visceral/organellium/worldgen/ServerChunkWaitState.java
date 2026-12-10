// [DELTA] Organellium (2026-10-20) - Module: neoforge - Estado de la espera del server thread.
//
// QUE REGISTRA:
//   El server thread entra a `ServerChunkCache.getChunk(...)` y, si el chunk no esta listo,
//   se QUEDA en `MainThreadExecutor.managedBlock` (ServerChunkCache.java:159) -> el pipeline
//   de chunks lo tiene bloqueado. Vanilla pumps el despacho DESDE el propio `pollTask()`
//   (ServerChunkCache.java:563 -> runDistanceManagerUpdates -> chunkMap.runGenerationTasks),
//   o sea: el unico bombeo del mundo funciona MIENTRE el server thread esta bloqueado.
//
//   REGLA (no estaba escrita en ningun doc, sale de ahi):
//     El despacho de generacion tiene que poder correr CON EL SERVER THREAD BLOQUEADO.
//     Si se mueve al tick loop, el arranque se cuelga en `MinecraftServer.setInitialSpawn`
//     (el server pide el chunk de spawn antes de que exista el loop de ticks) => deadlock
//     con TODOS los ejecutores ociosos. Firma medida: build/_jstack_f3.txt.
//
//   Este estado es la entrada del watchdog: dice QUE chunk espera el server thread y
//   DESDE CUANDO. Con eso, un cuelgue deja de ser un misterio de dias y pasa a ser una
//   linea de log (docs/plans/post-noche-memoria.md F1b.25/F1b.26).
//
// Solo lo escribe el server thread (un solo escritor). Los lectores (watchdog) usan volatile.
package team.visceral.organellium.worldgen;

import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.concurrent.atomic.LongAdder;

/**
 * Estado compartido: "el server thread esta esperando el chunk (x,z) status S desde T".
 *
 * <p>Reentrancia: {@code getChunk} puede anidarse (carga de chunk durante el propio
 * getChunk). Se guarda la entrada EXTERNA (la primera) y la interna se cuenta aparte.</p>
 */
public final class ServerChunkWaitState {

    private static final ServerChunkWaitState INSTANCE = new ServerChunkWaitState();

    /**
     * Profundidad de anidamiento POR HILO.
     *
     * <p>POR QUE un ThreadLocal y no un contador global: `getChunk` se puede llamar desde
     * varios hilos y un contador compartido mezclaria las entradas y las salidas (un hilo que
     * sale "de mas" descuenta la profundidad del otro y el conteo de "llamadas" se infla). El
     * hilo que importa para la espera es el SERVER THREAD, y su espera se mide con el
     * `waiting` volatil.</p>
     */
    private final ThreadLocal<int[]> depth = ThreadLocal.withInitial(() -> new int[1]);

    private volatile int waitX;
    private volatile int waitZ;
    /**
     * [DELTA] MEMORIA (2026-12-10): se guarda el ChunkStatus, NO su nombre.
     *
     * <p>POR QUE: {@code ChunkStatus.getName()} es
     * {@code BuiltInRegistries.CHUNK_STATUS.getKey(this).toString()} - aloca una cadena en CADA
     * llamada - y aqui se llamaba en cada {@code getChunk}. Medido con JFR: 2,54 GB en 60 s,
     * el primer frame no-JDK era {@code ResourceLocation.toString()}. Ahora el nombre se forma
     * solo cuando el watchdog lo LEE (raro), no cuando el server espera (siempre). (x_x)</p>
     */
    private volatile ChunkStatus waitStatus;
    /** Si alguna vez se entro (distingue "nunca" de "status nulo"). (o_-) */
    private volatile boolean statusVisto;
    private volatile long waitSinceNanos;
    private volatile boolean waiting;

    /** El server del que se registro la espera (lo pone el mixin). */
    private volatile MinecraftServer server;

    private final LongAdder calls = new LongAdder();
    /** Llamadas que bloquearon de verdad (> 10 ms): las que son "espera". */
    private final LongAdder slowCalls = new LongAdder();
    private final LongAdder slowSumNs = new LongAdder();
    /** Maximo (AtomicLong: LongAdder no tiene accumulateAndGet). */
    private final java.util.concurrent.atomic.AtomicLong maxWaitNs =
            new java.util.concurrent.atomic.AtomicLong();
    private final LongAdder timeouts = new LongAdder();

    private ServerChunkWaitState() {
    }

    public static ServerChunkWaitState getInstance() {
        return INSTANCE;
    }

    /** El server thread entra a getChunk (el chunk puede estar listo o no). */
    public void enter(int x, int z, ChunkStatus status, MinecraftServer server) {
        if (this.server == null && server != null) {
            this.server = server;
        }
        // SIEMPRE se actualiza el registro (no solo en la entrada mas externa): si una llamada
        // anterior termino por EXCEPCION (el hook de RETURN no corre) el contador de profundidad
        // queda desfasado, y con esta regla el siguiente getChunk deja el registro al dia =>
        // el watchdog no puede reportar un atasco con datos viejos.
        waitX = x;
        waitZ = z;
        waitStatus = status;
        statusVisto = true;
        waitSinceNanos = System.nanoTime();
        waiting = true;
        depth.get()[0]++;
    }

    /** El server thread sale de getChunk. */
    public void exit() {
        int[] d = depth.get();
        d[0]--;
        if (d[0] <= 0) {
            d[0] = 0;
            if (waiting) {
                waiting = false;
                long ns = System.nanoTime() - waitSinceNanos;
                calls.increment();
                // "Espera" de verdad: bloquear mas de 10 ms. El camino rapido de `getChunk`
                // (chunk ya en cache) entra y sale en microsegundos: contarlo como espera
                // inflaria la media y esconderia el numero que importa.
                if (ns > 10_000_000L) {
                    slowCalls.increment();
                    slowSumNs.add(ns);
                }
                maxWaitNs.accumulateAndGet(ns, Math::max);
            }
        }
    }

    /** Contabiliza una espera que supero el umbral (lo llama el watchdog). */
    public void countTimeout() {
        timeouts.increment();
    }

    /**
     * Resetea el estado (usado por el watchdog cuando la espera resulto ser un camino de
     * EXCEPCION).
     *
     * <p>POR QUE existe: `ServerChunkCache.getChunk` puede LANZAR
     * (`IllegalStateException("Chunk not there when requested")`, ServerChunkCache.java:163) y
     * en ese caso el hook de RETURN NO se ejecuta => el contador de profundidad queda
     * desfasado y el estado quedaria "esperando" para siempre => el watchdog reportaria un
     * atasco fantasma. El watchdog comprueba el STACK del server thread antes de volcar: si no
     * esta dentro de `getChunk`, resetea.</p>
     */
    public void reset() {
        depth.get()[0] = 0;
        waiting = false;
        waitSinceNanos = 0L;
    }

    /** El server del que se registro la espera (null si todavia no hubo ninguna). */
    public MinecraftServer server() {
        return server;
    }

    public boolean isWaiting() {
        return waiting;
    }

    public int waitX() {
        return waitX;
    }

    public int waitZ() {
        return waitZ;
    }

    public String waitStatus() {
        if (!statusVisto) {
            return "-";
        }
        ChunkStatus s = waitStatus;
        return s == null ? "?" : s.getName();
    }

    /** Nanoseconds desde que el server thread entro al getChunk actual. */
    public long waitNanos() {
        return waiting ? System.nanoTime() - waitSinceNanos : 0L;
    }

    public long waitCount() {
        return calls.sum();
    }

    /** Llamadas que bloquearon mas de 10 ms. */
    public long slowCount() {
        return slowCalls.sum();
    }

    public long maxWaitMs() {
        return maxWaitNs.get() / 1_000_000L;
    }

    public long timeoutCount() {
        return timeouts.sum();
    }

    /** Reporte corto para la linea del harness. */
    public String report() {
        long slow = slowCalls.sum();
        double meanSlow = slow > 0 ? (slowSumNs.sum() / (double) slow) / 1e6 : 0.0;
        String base = String.format(java.util.Locale.ROOT,
                "getChunk llamadas=%d lentas(>10ms)=%d media_lenta=%.0fms max=%dms timeouts=%d",
                calls.sum(), slow, meanSlow, maxWaitMs(), timeouts.sum());

        // [DELTA] (2026-10-30) LA TABLA DE CULPABLES. Solo con `organellium.probe.getchunk`: con la
        // bandera apagada `report()` devuelve cadena vacia y esta linea sale identica a antes. (o_-)
        String atribucion = GetChunkAtribucion.report();

        return atribucion.isEmpty() ? base : base + "\n" + atribucion;
    }
}
