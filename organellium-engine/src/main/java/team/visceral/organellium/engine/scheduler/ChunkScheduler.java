// [DELTA] Organellium (2026-08-28) - Module: engine
package team.visceral.organellium.engine.scheduler;

import team.visceral.cytoplasm.scheduler.TaskGraph;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Chunk scheduler (Engine F8, capa 1): models the vanilla worldgen DAG.
 *
 * <p>Each chunk column is a 12-phase chain (EMPTY → FULL, see {@link ChunkPhaseOrder}).
 * A chunk-phase task depends on (a) the previous phase of the same chunk and (b) any
 * neighbour phases registered via {@link #requireNeighbourPhase}. The worker pool
 * drains {@link #readyTasks()} in priority order (closest to the player first).</p>
 *
 * <p>Pure logic, no executor, no Minecraft dependency — execution strategy is the
 * caller's (the NeoForge bridge in {@code impl/server/} plugs the worker pool in).
 * Backed by {@link TaskGraph} from Cytoplasm: reuse, do not reinvent.</p>
 */
public class ChunkScheduler {

    private final TaskGraph<ChunkTask> graph = new TaskGraph<>();
    private final Map<ChunkTaskKey, Integer> priorityByKey = new HashMap<>();

    /**
     * Registers a chunk column: creates the full 12-phase chain with intra-chunk
     * dependencies (EMPTY → STRUCTURE_STARTS → … → FULL). Idempotent per position.
     *
     * @param priority initial scheduling priority (lower = closer = sooner)
     */
    public void registerChunk(ChunkPosition pos, int priority) {
        String previous = null;
        for (String phase : ChunkPhaseOrder.phases()) {
            ChunkTaskKey key = ChunkTaskKey.of(pos, phase);
            priorityByKey.put(key, priority);
            graph.node(key, new ChunkTask(pos, phase, priority));
            if (previous != null) {
                graph.dependsOn(key, ChunkTaskKey.of(pos, previous));
            }
            previous = phase;
        }
    }

    /**
     * Adds a cross-chunk dependency: {@code phase} of {@code pos} cannot run until
     * {@code requiredPhase} of {@code neighbourPos} is done. Both positions must be
     * registered first; missing keys are created on demand (blocked until done).
     */
    public void requireNeighbourPhase(ChunkPosition pos, String phase,
                                      ChunkPosition neighbourPos, String requiredPhase) {
        graph.dependsOn(ChunkTaskKey.of(pos, phase), ChunkTaskKey.of(neighbourPos, requiredPhase));
    }

    /**
     * All runnable tasks (deps satisfied, not done), sorted by priority then phase
     * order — nearest chunks first, earlier phases first for stable expansion.
     */
    public synchronized List<ChunkTask> readyTasks() {
        List<ChunkTask> ready = new ArrayList<>();
        for (Object keyObj : graph.readyTasks()) {
            ChunkTaskKey key = (ChunkTaskKey) keyObj;
            ChunkTask task = graph.node(key, null).payload();
            if (task != null) {
                ready.add(task);
            }
        }
        ready.sort(Comparator
                .comparingInt((ChunkTask t) -> priorityOf(t))
                .thenComparingInt(t -> ChunkPhaseOrder.indexOf(t.phase())));
        return ready;
    }

    /** Current live priority of a task (updatePriority keeps the payload stale). */
    private int priorityOf(ChunkTask task) {
        return priorityByKey.getOrDefault(ChunkTaskKey.of(task.position(), task.phase()),
                task.priority());
    }

    /** Marks a chunk-phase done, unblocking dependents. Synchronized so parallel workers
     *  cannot race on the same task (the pool double-checks isPhaseDone under the same lock). */
    public synchronized void markPhaseDone(ChunkPosition pos, String phase) {
        graph.markDone(ChunkTaskKey.of(pos, phase));
    }

    /** True if the chunk-phase task exists and is done. */
    public boolean isPhaseDone(ChunkPosition pos, String phase) {
        return graph.isDone(ChunkTaskKey.of(pos, phase));
    }

    /** True if the full chain of a chunk is done (reached FULL). */
    public boolean isChunkComplete(ChunkPosition pos) {
        String full = ChunkPhaseOrder.phases().get(ChunkPhaseOrder.phases().size() - 1);
        return isPhaseDone(pos, full);
    }

    /** Updates the scheduling priority of all phases of a chunk (player moved). */
    public void updatePriority(ChunkPosition pos, int newPriority) {
        for (String phase : ChunkPhaseOrder.phases()) {
            ChunkTaskKey key = ChunkTaskKey.of(pos, phase);
            priorityByKey.put(key, newPriority);
        }
    }
    /** Removes a chunk column and all its phases (unloaded). Dependents stay blocked. */
    public void removeChunk(ChunkPosition pos) {
        for (String phase : ChunkPhaseOrder.phases()) {
            ChunkTaskKey key = ChunkTaskKey.of(pos, phase);
            graph.removeKey(key);
            priorityByKey.remove(key);
        }
    }

    /** Removes all chunks and phases (world reset / bridge disable). */
    public void clear() {
        graph.clear();
        priorityByKey.clear();
    }

    /** Number of chunk-phase tasks currently in the graph. */
    public int taskCount() {
        return graph.size();
    }

    /** Number of registered chunk columns (taskCount / 12). */
    public int chunkCount() {
        return graph.size() / ChunkPhaseOrder.phases().size();
    }

    /**
     * FASE 2.9.B — registra UNA fase individual de un chunk (no la cadena completa).
     *
     * <p>El scheduler vanilla-driven path (FASE 2.9.B) no conoce la cadena completa:
     * vanilla pide fases una por una via {@code ChunkStep.apply}. Este metodo
     * registra solo la fase solicitada, con su dependencia de la fase inmediata
     * anterior SOLO si esa anterior ya fue registrada. Asi el scheduler puede
     * ejecutar la fase en paralelo sin bloquearse esperando fases que vanilla
     * jamas pidio (p.ej. FEATURES si el motor no la controla).</p>
     *
     * <p>Idempotente: registrar dos veces la misma fase es no-op (el nodo ya existe).</p>
     *
     * @return true si la fase fue registrada por primera vez
     */
    public synchronized boolean registerPhase(ChunkPosition pos, String phase, int priority) {
        ChunkTaskKey key = ChunkTaskKey.of(pos, phase);
        if (graph.node(key, null) != null) {
            // Already registered; refresh priority only.
            priorityByKey.put(key, priority);
            return false;
        }
        priorityByKey.put(key, priority);
        graph.node(key, new ChunkTask(pos, phase, priority));
        // Depend on the immediately-preceding phase ONLY if it is already
        // registered. Vanilla-driven registration is sparse (only the phases
        // the motor controls); chaining to a phase that will never be
        // registered would deadlock the task.
        String previous = ChunkPhaseOrder.previous(phase);
        if (previous != null) {
            ChunkTaskKey prevKey = ChunkTaskKey.of(pos, previous);
            if (graph.node(prevKey, null) != null) {
                graph.dependsOn(key, prevKey);
            }
        }
        return true;
    }

    /** True si la fase esta registrada (nodo existe). */
    public synchronized boolean isPhaseRegistered(ChunkPosition pos, String phase) {
        return graph.node(ChunkTaskKey.of(pos, phase), null) != null;
    }
}
