// [DELTA] Organellium (2026-10-20) - Module: neoforge - WATCHDOG de atasco del pipeline.
//
// QUE HACE:
//   Detecta que el SERVER THREAD esta bloqueado esperando un chunk y, si la espera pasa el
//   umbral, vuelca QUIEN tiene el chunk. Convierte el cuelgue (que hasta ahora exigia un
//   jstack manual) en una linea de log.
//
// POR QUE (la leccion, escrita):
//   `docs/plans/post-noche-memoria.md` F1b.25/F1b.26: el cuelgue en
//   `MinecraftServer.setInitialSpawn` costo DIAS y se termino diagnosticando con un jstack
//   a mano (build/_jstack_f3.txt) que hay que provocar a mano. La leccion del propio
//   proyecto: "20 minutos de corridas cuando la respuesta estaba a UN GREP".
//   Esto es la version permanente de esa leccion: el watchdog esta SIEMPRE mirando.
//
// QUE DUMPEA (y por que cada cosa):
//   1. cuanto espera el server thread y QUE chunk espera (la pregunta que nadie podia
//      responder sin jstack).
//   2. el stack del server thread: donde esta bloqueado de verdad.
//   3. los futures del holder del chunk: que status quedo a medias (= que fase no
//      completo).
//   4. el estado de las TAREAS de generacion (creadas/despachadas/servidas/canceladas) y
//      cuantas siguen encoladas.
//   5. el estado de NUESTRO pool (activos/cola) y del area lock (que puede MATAR al pool:
//      `ChunkAreaLock.acquire` usa `StampedLock.writeLock()` BLOQUEANTE y con 6 workers
//      solapados los 6 pueden morir => el future nunca completa => el mundo se cuelga).
//   6. un VEREDICTO con la hipotesis mas probable, para no tener que pensar bajo presion.
//
// QUE NO HACE:
//   - No mata nada ni reanuda nada: SOLO observa. (Matar el mundo a mitad de generacion
//     deja el save corrupto; el fail-fast se decide aparte, con el dato del watchdog.)
//   - No tira excepciones ni toca el estado del juego.
//
// Default ON. Ajustes: -Dorganellium.watchdog.thresholdMs (default 5000),
//                    -Dorganellium.watchdog.periodMs (default 2000).
package team.visceral.organellium.worldgen;

import com.mojang.datafixers.util.Pair;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ServerStallWatchdog {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Watchdog");

    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.watchdog.enabled", "true"));
    private static final long THRESHOLD_MS =
            Long.getLong("organellium.watchdog.thresholdMs", 5000L);
    private static final long PERIOD_MS =
            Long.getLong("organellium.watchdog.periodMs", 2000L);

    private static final ServerStallWatchdog INSTANCE = new ServerStallWatchdog();

    /** Arranque perezoso (una vez): el hilo se crea en la primera espera registrada. */
    private final AtomicBoolean started = new AtomicBoolean(false);
    /** Ultimo volcado: evita spamear el mismo atasco cada 2 s. */
    private volatile long lastDumpNanos;
    private volatile long lastDumpWaitMs;

    // [DELTA] (2026-11-24) **EL OTRO ATASCO: EL SPAWN.** `check()` solo mira la espera de `getChunk`,
    // y el cuelgue que costo la tarde NO esta ahi: el server esta en
    // `prepareLevels -> while (getTickingGenerated() < 529) waitUntilNextTick()`, o sea pidiendo
    // chunks TICKING que nadie produce. Todos los hilos en park, CPU a 0 y el watchdog callado
    // (porque `serverThreadIsInsideGetChunk` da false y ademas resetea el estado). Aqui se vigila
    // ese otro bucle por su marcador propio: el mundo NO ha tickeado todavia (`getTickCount()==0`)
    // y `getTickingGenerated()` no se mueve. (x_x)
    private volatile int spawnUltimoTicking = -1;
    private volatile long spawnUltimoAvance;
    private volatile long spawnUltimoVolcado;

    private ServerStallWatchdog() {
    }

    public static ServerStallWatchdog getInstance() {
        return INSTANCE;
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /** Arranca el hilo (idempotente). Lo llama el mixin en la primera espera. */
    public void ensureStarted() {
        if (!ENABLED || !started.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(this::loop, "organellium-stall-watchdog");
        t.setDaemon(true);
        t.start();
        LOGGER.info("[Watchdog] activo: umbral={}ms periodo={}ms", THRESHOLD_MS, PERIOD_MS);
    }

    private void loop() {
        while (true) {
            try {
                Thread.sleep(PERIOD_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            try {
                check();
                checkSpawnPrep();
            } catch (Throwable t) {
                // El watchdog NUNCA puede tumbar el juego: es un instrumento.
                LOGGER.warn("[Watchdog] fallo interno (ignorado): {}", t.toString());
            }
        }
    }

    private void check() {
        ServerChunkWaitState st = ServerChunkWaitState.getInstance();
        if (!st.isWaiting()) {
            return;
        }
        long waitMs = st.waitNanos() / 1_000_000L;
        if (waitMs < THRESHOLD_MS) {
            return;
        }
        // COMPROBACION: el server thread tiene que estar REALMENTE dentro de getChunk. Si no lo
        // esta, el estado quedo desfasado (excepcion en getChunk => el hook de RETURN no
        // corrio) => se resetea y no se reporta un atasco fantasma.
        if (!serverThreadIsInsideGetChunk(st)) {
            st.reset();
            return;
        }
        // Rate limit: una linea cada 30 s mientras el atasco sigue.
        long now = System.nanoTime();
        long sinceLast = now - lastDumpNanos;
        if (lastDumpNanos != 0 && sinceLast < 30_000_000_000L && waitMs < lastDumpWaitMs + 5000) {
            return;
        }
        lastDumpNanos = now;
        lastDumpWaitMs = waitMs;
        st.countTimeout();
        dump(st, waitMs);
    }

        /**
     * [DELTA] (2026-11-24) EL ATASCO DEL SPAWN, convertido en linea de log.
     *
     * <p>Marcador, sin mixin y sin tocar el server thread: el mundo aun no ha tickeado
     * ({@code getTickCount() == 0}) y {@code getTickingGenerated()} no se mueve. Eso es exactamente
     * el bucle de {@code prepareLevels}. Se publica lo mismo que el otro volcado (tareas, pool, area
     * lock, futures, pipeline) porque el veredicto es el mismo: alguien tiene que producir esos
     * chunks y no los produce nadie. (o_-)</p>
     */
    private void checkSpawnPrep() {
        net.minecraft.server.MinecraftServer server =
                net.neoforged.neoforge.server.ServerLifecycleHooks.getCurrentServer();
        if (server == null || server.getTickCount() != 0) {
            this.spawnUltimoTicking = -1;
            return;
        }
        net.minecraft.server.level.ServerLevel ow;
        try {
            ow = server.overworld();
        } catch (Throwable t) {
            return;
        }
        if (ow == null) {
            this.spawnUltimoTicking = -1;
            return;
        }
        int ticking = ow.getChunkSource().getTickingGenerated();
        long ahora = System.nanoTime();
        if (ticking != this.spawnUltimoTicking) {
            this.spawnUltimoTicking = ticking;
            this.spawnUltimoAvance = ahora;
            return;
        }
        if (this.spawnUltimoAvance == 0) {
            this.spawnUltimoAvance = ahora;
            return;
        }
        long paradoMs = (ahora - this.spawnUltimoAvance) / 1_000_000L;
        if (paradoMs < THRESHOLD_MS) {
            return;
        }
        if (this.spawnUltimoVolcado != 0 && (ahora - this.spawnUltimoVolcado) < 30_000_000_000L) {
            return;
        }
        this.spawnUltimoVolcado = ahora;
        ChunkDispatchStats ds = ChunkDispatchStats.getInstance();
        long[] hist = ds.taskPhaseHistogram();
        LOGGER.warn("[Watchdog] ATASCO EN EL SPAWN: {} ms sin avanzar con tickingGenerated={}"
                        + " (el server espera ~529 chunks TICKING en prepareLevels)",
                paradoMs, ticking);
        LOGGER.warn("[Watchdog]   cargados={} | tareas: created={} alive={} | fase[creada={}"
                        + " despachada={} servida={} cancelada={}] encoladas={}",
                ow.getChunkSource().getLoadedChunksCount(),
                ds.tasksCreatedCount(), ds.tasksAliveCount(),
                hist[0], hist[1], hist[2], hist[3], ds.enqueuePendingCount());
        LOGGER.warn("[Watchdog]   pool: {} | areaLock: {} | pendingFutures={}",
                WorldgenPhaseOffloader.getInstance().poolSummary(),
                ChunkAreaLock.telemetry(),
                PendingPhaseFutures.getInstance().size());
        LOGGER.warn("[Watchdog]   pipeline: {}", ServerChunkPipeline.getInstance().report());
        LOGGER.warn("[Watchdog]   VEREDICTO: nadie produce los chunks del spawn. Si `tareas` tiene"
                + " encoladas>0 con alive=0 es una TAREA PERDIDA; si `pool` esta a 0 y `areaLock`"
                + " bloqueado, es el cerrojo del area; si encoladas=0 y alive=0, el pedido no llego"
                + " al pipeline (banco: usa la cantera de mundo ya generado)");
    }

/** ¿El server thread esta dentro de `getChunk` (o del `managedBlock` que cuelga de el)? */
    private static boolean serverThreadIsInsideGetChunk(ServerChunkWaitState st) {
        MinecraftServer server = st.server();
        if (server == null) {
            return false;
        }
        Thread serverThread = server.getRunningThread();
        if (serverThread == null) {
            return false;
        }
        for (StackTraceElement f : serverThread.getStackTrace()) {
            String cn = f.getClassName();
            if (cn.endsWith("ServerChunkCache") || cn.endsWith("BlockableEventLoop")) {
                return true;
            }
        }
        return false;
    }

    private void dump(ServerChunkWaitState st, long waitMs) {
        ChunkPos pos = new ChunkPos(st.waitX(), st.waitZ());
        StringBuilder sb = new StringBuilder();
        sb.append("[Watchdog] ATASCO: server thread esperando ").append(waitMs).append("ms el chunk (")
                .append(pos.x).append(',').append(pos.z).append(") status=").append(st.waitStatus());

        // 1) donde esta bloqueado el server thread
        MinecraftServer server = st.server();
        Thread serverThread = server == null ? null : server.getRunningThread();
        if (serverThread != null) {
            sb.append(" | server-thread=").append(serverThread.getState());
            StackTraceElement[] frames = serverThread.getStackTrace();
            int n = Math.min(4, frames.length);
            for (int i = 0; i < n; i++) {
                String cn = frames[i].getClassName();
                sb.append(" <- ").append(cn.substring(cn.lastIndexOf('.') + 1))
                        .append('#').append(frames[i].getMethodName());
            }
        }
        LOGGER.warn(sb.toString());

        // 2) futures del holder: que status quedo a medias
        LOGGER.warn("[Watchdog]   holder {}: {}", pos, holderSummary(server, pos));

        // 3) tareas de generacion
        ChunkDispatchStats ds = ChunkDispatchStats.getInstance();
        long[] hist = ds.taskPhaseHistogram();
        LOGGER.warn("[Watchdog]   tareas: created={} alive={} | fase[creada={} despachada={} "
                        + "servida={} cancelada={}] encoladas={}",
                ds.tasksCreatedCount(), ds.tasksAliveCount(),
                hist[0], hist[1], hist[2], hist[3], ds.enqueuePendingCount());

        // 4) nuestro pool + area lock + futures pendientes + sonda
        LOGGER.warn("[Watchdog]   pool: {} | areaLock: {} | pendingFutures={}",
                WorldgenPhaseOffloader.getInstance().poolSummary(),
                ChunkAreaLock.telemetry(),
                PendingPhaseFutures.getInstance().size());
        LOGGER.warn("[Watchdog]   pipeline: {}", ServerChunkPipeline.getInstance().report());

        // 5) veredicto
        LOGGER.warn("[Watchdog]   VEREDICTO: {}", verdict(server));
    }

    /** Future por status del holder: DONE-ok / DONE-error / PENDING. */
    private static String holderSummary(MinecraftServer server, ChunkPos pos) {
        if (server == null) {
            return "sin server";
        }
        try {
            ServerLevel overworld = server.overworld();
            if (overworld == null) {
                return "sin overworld";
            }
            ChunkMap cm = overworld.getChunkSource().chunkMap;
            ChunkHolder holder = cm.getVisibleChunkIfPresent(pos.toLong());
            if (holder == null) {
                return "SIN HOLDER (el chunk ni existe todavia)";
            }
            List<Pair<ChunkStatus, CompletableFuture<ChunkResult<ChunkAccess>>>> futures = holder.getAllFutures();
            StringBuilder sb = new StringBuilder();
            for (Pair<ChunkStatus, CompletableFuture<ChunkResult<ChunkAccess>>> p : futures) {
                CompletableFuture<ChunkResult<ChunkAccess>> f = p.getSecond();
                if (f == null) {
                    continue;
                }
                String state;
                if (!f.isDone()) {
                    state = "PENDING";
                } else {
                    ChunkResult<ChunkAccess> r = f.getNow(null);
                    state = (r != null && r.isSuccess()) ? "ok" : "err";
                }
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                sb.append(p.getFirst().getName()).append('=').append(state);
            }
            return sb.length() == 0 ? "sin futures" : sb.toString();
        } catch (Throwable t) {
            return "error: " + t;
        }
    }

    /** Hipotesis mas probable, en una linea, segun el estado observado. */
    private static String verdict(MinecraftServer server) {
        ChunkAreaLock.Snapshot area = ChunkAreaLock.snapshot();
        WorldgenPhaseOffloader pool = WorldgenPhaseOffloader.getInstance();
        int poolActive = pool.poolActive();
        int poolSize = pool.poolSize();
        int areaWaiting = (int) area.waiting();
        if (poolSize > 0 && areaWaiting >= poolSize) {
            return "DEADLOCK DEL AREA LOCK: los " + poolSize + " workers esperan el area lock "
                    + "(areaWaiting=" + areaWaiting + ") => el future de la fase nunca completa";
        }
        if (poolActive == 0 && ChunkDispatchStats.getInstance().enqueuePendingCount() == 0) {
            return "FUTURO HUERFANO: no hay nadie trabajando ni nada encolado => la cadena de "
                    + "generacion de este chunk no se va a completar (revisar el despacho y los "
                    + "futures de fase)";
        }
        if (poolActive > 0) {
            return "en curso: el pool tiene " + poolActive + " workers activos (hay trabajo en vuelo)";
        }
        if (server != null) {
            return "en curso: hay trabajo encolado pero ningun worker activo (revisar el BOMBO del "
                    + "despacho: el despacho tiene que correr con el server thread bloqueado)";
        }
        return "sin datos";
    }

    /** Reporte corto para la linea del harness. */
    public String report() {
        return String.format(Locale.ROOT, "[Watchdog] umbral=%dms timeouts=%d", THRESHOLD_MS,
                ServerChunkWaitState.getInstance().timeoutCount());
    }
}
