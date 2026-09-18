// [DELTA] Organellium (2026-09-11) - Module: neoforge - FASE 2.9
//
// FASE 2.9 — OrganelliumChunkTaskDriver.
//
// Punto de INVERSION DE CONTROL: vanilla ejecuta las fases de chunks via su
// `ChunkGenerationTask` (secuencial, un chunk a la vez). Este driver toma las
// fases que el `ChunkStepOffloadMixin` intercepto (registradas en
// `PendingPhaseFutures`), las ejecuta REALES en el `WorldgenPhaseOffloader`
// pool y completa el future que vanilla espera.
//
// Análogo a C2ME: es el `TheChunkSystem` driver que reemplaza el
// `ChunkMap.runGenerationTasks()` vanilla.
//
// Flow:
//   1. Vanilla llama `ChunkStep.apply()` -> mixin (schedulerDriven) captura el
//      contexto (chunk, phase) + registra un pending future + retorna ese future.
//   2. `ChunkMap.runGenerationTasks()` (mixin) llama `driver.pump()`.
//   3. `pump()` drena `PendingPhaseFutures` y despacha cada fase al pool.
//   4. El worker ejecuta `OrganelliumPhaseExecutor.execute(x, z, phase)` (apply
//      REAL con completeChunkGeneration) y completa el pending future.
//   5. Vanilla recibe el future completado y continua la cadena.
//
// FASE 2.9.B (redesign, 2026-09-11): el driver drena PendingPhaseFutures, NO el
// DAG de telemetria del ChunkScheduler. Razon: `onChunkScheduled` registra las
// 12 fases del chunk (telemetria FASE 2.1) con dependencias; drenar
// `readyTasks()` ejecutaba fases no-safe (EMPTY, INITIALIZE_LIGHT) y el executor
// leia un contexto sobrescrito de otra fase -> ISE. Reproducido en gametest16.log.
// El scheduler-driven solo controla las 4 fases SAFE (BIOMES/NOISE/SURFACE/CARVERS).
//
// Multiplayer-first: la prioridad futura vendra de `ChunkScheduler.updatePriority`
// (cercania al player). Hoy el pool del offloader es FIFO.

package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.ChunkAccess;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * FASE 2.9 — driver que conecta las fases interceptadas por el mixin con el
 * {@link WorldgenPhaseOffloader} pool via {@link OrganelliumPhaseExecutor}.
 *
 * <p>Es el heartbeat del scheduler-driven worldgen: cada llamada a
 * {@link #pump()} drena los pending futures y los ejecuta en paralelo. Cuando
 * el motor o el flag schedulerDriven estan OFF, {@link #pump()} es no-op
 * (vanilla sigue como source of truth).</p>
 */
public final class OrganelliumChunkTaskDriver {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/ChunkTaskDriver");

    private static final OrganelliumChunkTaskDriver INSTANCE = new OrganelliumChunkTaskDriver();

    /** Sin jugadores: la prioridad cae a distancia al origen. */
    private static final int[] EMPTY_PLAYERS = new int[0];

    /** Guard de reentrada: pump() se llama desde el server thread; no re-entrar. */
    private final AtomicBoolean pumping = new AtomicBoolean(false);

    /** Telemetria. */
    private final AtomicLong tasksDispatched = new AtomicLong();
    private final AtomicLong tasksCompleted = new AtomicLong();
    private final AtomicLong tasksFailed = new AtomicLong();
    /** FASE 2.9.C — pumps que aplicaron orden por proximidad. */
    private final AtomicLong prioritizedBatches = new AtomicLong();
    /** Log one-shot: confirma en runtime que el path scheduler-driven se activo. */
    private final AtomicBoolean firstDispatchLogged = new AtomicBoolean(false);

    private OrganelliumChunkTaskDriver() {
    }

    public static OrganelliumChunkTaskDriver getInstance() {
        return INSTANCE;
    }

    /**
     * Drena los pending futures del mixin y los despacha al pool de workers.
     * No-op si motor/schedulerDriven OFF o si ya hay un pump en curso. Sin
     * jugadores (headless/tests), la prioridad usa la distancia al origen.
     *
     * @return numero de tasks despachadas en esta llamada
     */
    public int pump() {
        return pump(EMPTY_PLAYERS);
    }

    /**
     * Scheduler-driven pump con prioridad por jugador.
     *
     * @param playerChunkXZ pares aplanados {@code [x0,z0,x1,z1,...]} con las
     *                      coordenadas de chunk de los jugadores en la
     *                      dimension objetivo. Vacio si no hay jugadores.
     * @return numero de tasks despachadas en esta llamada
     */
    public int pump(int[] playerChunkXZ) {
        if (!EngineConfig.motorEnabled() || !EngineConfig.schedulerDriven()) {
            return 0;
        }
        if (!pumping.compareAndSet(false, true)) {
            return 0; // reentrada
        }
        try {
            List<PendingPhaseFutures.Pending> pending =
                    PendingPhaseFutures.getInstance().claimAll();
            if (pending.isEmpty()) {
                return 0;
            }
            if (firstDispatchLogged.compareAndSet(false, true)) {
                LOGGER.info("[FASE 2.9] scheduler-driven ACTIVO en runtime: primer dispatch de {} fase(s), players={}",
                        pending.size(), playerChunkXZ.length / 2);
            }
            // FASE 2.9.C — multiplayer-first: despachar primero los chunks que
            // un jugador esta esperando. El pool es FIFO, asi que el orden de
            // submit define el orden de servicio del backlog de este tick.
            if (EngineConfig.playerPriority()) {
                sortByProximity(pending, playerChunkXZ);
                prioritizedBatches.incrementAndGet();
            }
            ExecutorService pool = WorldgenPhaseOffloader.getInstance().getPool();
            int dispatched = 0;
            for (PendingPhaseFutures.Pending p : pending) {
                final int px = p.chunkX();
                final int pz = p.chunkZ();
                final String phase = p.phase();
                final CompletableFuture<ChunkAccess> future = p.future();
                try {
                    pool.execute(() -> {
                        try {
                            ChunkAccess result =
                                    OrganelliumPhaseExecutor.getInstance().execute(px, pz, phase);
                            future.complete(result);
                            tasksCompleted.incrementAndGet();
                        } catch (Throwable t) {
                            tasksFailed.incrementAndGet();
                            LOGGER.warn("[FASE 2.9] task ({},{}) {} fallo", px, pz, phase, t);
                            // Completa exceptional para desbloquear a vanilla
                            // (no dejar el holder colgado).
                            future.completeExceptionally(t);
                        }
                    });
                    tasksDispatched.incrementAndGet();
                    dispatched++;
                } catch (RejectedExecutionException e) {
                    // Pool shutting down — unblock vanilla for the claimed phase.
                    future.completeExceptionally(e);
                    break;
                }
            }
            return dispatched;
        } finally {
            pumping.set(false);
        }
    }

    /**
     * FASE 2.9.C — ordena in-place por distancia cuadrada al jugador mas
     * cercano. Sin jugadores, ordena por distancia al origen (cubre spawn y
     * forced chunks en headless). El sort es estable: los empates conservan el
     * orden de claim, asi que el resultado es determinista para un mismo mapa.
     */
    static void sortByProximity(List<PendingPhaseFutures.Pending> pending,
                                int[] playerChunkXZ) {
        pending.sort(Comparator.comparingLong(
                p -> proximityScore(p.chunkX(), p.chunkZ(), playerChunkXZ)));
    }

    /**
     * Score de prioridad (menor = mas urgente). Con jugadores, distancia
     * cuadrada al mas cercano; sin jugadores, distancia cuadrada al origen.
     */
    static long proximityScore(int chunkX, int chunkZ, int[] playerChunkXZ) {
        if (playerChunkXZ == null || playerChunkXZ.length < 2) {
            return (long) chunkX * chunkX + (long) chunkZ * chunkZ;
        }
        long best = Long.MAX_VALUE;
        for (int i = 0; i + 1 < playerChunkXZ.length; i += 2) {
            long dx = (long) chunkX - playerChunkXZ[i];
            long dz = (long) chunkZ - playerChunkXZ[i + 1];
            long d = dx * dx + dz * dz;
            if (d < best) {
                best = d;
            }
        }
        return best;
    }

    /** true si el motor+flag estan ON (el driver tiene control). */
    public boolean isActive() {
        return EngineConfig.motorEnabled() && EngineConfig.schedulerDriven();
    }

    public long tasksDispatched() {
        return tasksDispatched.get();
    }

    public long tasksCompleted() {
        return tasksCompleted.get();
    }

    public long tasksFailed() {
        return tasksFailed.get();
    }

    public String report() {
        return "driver_active=" + isActive()
                + " | dispatched=" + tasksDispatched()
                + " | completed=" + tasksCompleted()
                + " | failed=" + tasksFailed()
                + " | playerPriority=" + EngineConfig.playerPriority()
                + " | prioritizedBatches=" + prioritizedBatches();
    }

    /** FASE 2.9.C — pumps que aplicaron el orden por proximidad. */
    public long prioritizedBatches() {
        return prioritizedBatches.get();
    }

    /** Reset para tests / world reload. */
    public void reset() {
        tasksDispatched.set(0);
        tasksCompleted.set(0);
        tasksFailed.set(0);
        prioritizedBatches.set(0);
        firstDispatchLogged.set(false);
    }
}
