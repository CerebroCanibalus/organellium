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

    /** Guard de reentrada: pump() se llama desde el server thread; no re-entrar. */
    private final AtomicBoolean pumping = new AtomicBoolean(false);

    /** Telemetria. */
    private final AtomicLong tasksDispatched = new AtomicLong();
    private final AtomicLong tasksCompleted = new AtomicLong();
    private final AtomicLong tasksFailed = new AtomicLong();

    private OrganelliumChunkTaskDriver() {
    }

    public static OrganelliumChunkTaskDriver getInstance() {
        return INSTANCE;
    }

    /**
     * Drena los pending futures del mixin y los despacha al pool de workers.
     * No-op si motor/schedulerDriven OFF o si ya hay un pump en curso.
     *
     * @return numero de tasks despachadas en esta llamada
     */
    public int pump() {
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
                + " | failed=" + tasksFailed();
    }

    /** Reset para tests / world reload. */
    public void reset() {
        tasksDispatched.set(0);
        tasksCompleted.set(0);
        tasksFailed.set(0);
    }
}
