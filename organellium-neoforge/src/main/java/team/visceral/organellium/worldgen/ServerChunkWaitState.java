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

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Estado compartido: "el server thread esta esperando el chunk (x,z) status S desde T".
 *
 * <p>Reentrancia: {@code getChunk} puede anidarse (carga de chunk durante el propio
 * getChunk). Se guarda la entrada EXTERNA (la primera) y la interna se cuenta aparte.</p>
 */
public final class ServerChunkWaitState {

    private static final ServerChunkWaitState INSTANCE = new ServerChunkWaitState();

    /** Profundidad de anidamiento (solo el server thread la toca). */
    private final AtomicInteger depth = new AtomicInteger();

    private volatile int waitX;
    private volatile int waitZ;
    private volatile String waitStatus = "-";
    private volatile long waitSinceNanos;
    private volatile boolean waiting;

    /** El server del que se registro la espera (lo pone el mixin). */
    private volatile MinecraftServer server;

    private final LongAdder waits = new LongAdder();
    private final LongAdder totalWaitNs = new LongAdder();
    private final LongAdder maxWaitNs = new LongAdder();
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
        if (depth.getAndIncrement() == 0) {
            waitX = x;
            waitZ = z;
            waitStatus = status == null ? "?" : status.getName();
            waitSinceNanos = System.nanoTime();
            waiting = true;
        }
    }

    /** El server thread sale de getChunk. */
    public void exit() {
        int d = depth.decrementAndGet();
        if (d <= 0) {
            depth.set(0);
            if (waiting) {
                waiting = false;
                long ns = System.nanoTime() - waitSinceNanos;
                waits.increment();
                totalWaitNs.add(ns);
                maxWaitNs.accumulateAndGet(ns, Math::max);
            }
        }
    }

    /** Contabiliza una espera que supero el umbral (lo llama el watchdog). */
    public void countTimeout() {
        timeouts.increment();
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
        return waitStatus;
    }

    /** Nanoseconds desde que el server thread entro al getChunk actual. */
    public long waitNanos() {
        return waiting ? System.nanoTime() - waitSinceNanos : 0L;
    }

    public long waitCount() {
        return waits.sum();
    }

    public long maxWaitMs() {
        return maxWaitNs.sum() / 1_000_000L;
    }

    public long timeoutCount() {
        return timeouts.sum();
    }

    /** Reporte corto para la linea del harness. */
    public String report() {
        long n = waits.sum();
        double mean = n > 0 ? (totalWaitNs.sum() / (double) n) / 1e6 : 0.0;
        return String.format(java.util.Locale.ROOT,
                "esperas=%d media=%.0fms max=%dms timeouts=%d", n, mean, maxWaitMs(), timeouts.sum());
    }
}
