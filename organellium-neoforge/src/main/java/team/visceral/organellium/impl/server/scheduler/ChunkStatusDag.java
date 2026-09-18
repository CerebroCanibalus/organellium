// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.1
//
// ADR 0006 paso 1.1 — modela la progresion de ChunkStatus vanilla como un DAG
// de LaneScheduler.Step. REUTILIZA el ChunkPyramid de vanilla (no reimplementa
// la generacion): cada step delega a un StepAction (1.2 lo conecta a
// ChunkStep.apply / GenerationChunkHolder.applyStep).
//
// Dependencias: para aplicar stepTo(S) en el chunk P, el pyramid exige que el
// vecino a Chebyshev r este en `stepTo(S).accumulatedDependencies.get(r)`.
// Construimos la CLAUSURA transitiva desde (center, target) -> ningun dep queda
// sin nodo (si faltara, el step quedaria bloqueado para siempre).
//
// Gating de lane/GPU: PhasePolicy decide lane + GpuSuitability por status.
// NOISE/DF tienen kernels bit-exactos -> GPU OPTIONAL/PREFERRED; FEATURES
// escribe a vecinos -> GPU NEVER (serializacion la impone el host, 1.2).

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.status.ChunkStep;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.lane.LaneScheduler;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * ADR 0006 paso 1.1 — constructor del DAG de status para un chunk.
 */
public final class ChunkStatusDag {

    /** Identidad de nodo: (chunk, indice de ChunkStatus). */
    public record StepKey(long chunkKey, int statusIndex) {
    }

    /**
     * Ejecuta un step real y devuelve su future. 1.2 lo conecta a vanilla
     * (`ChunkMap.applyStep` -> `ChunkStep.apply`, que es asincrono).
     */
    public interface StepAction {
        java.util.concurrent.CompletableFuture<Void> run(ChunkPos pos, ChunkStatus status);
    }

    /** Lane + aptitud GPU por status (gate de seguridad + GPU bit-exact). */
    public interface PhasePolicy {
        AsyncTask.Lane laneFor(ChunkStatus status);

        LaneScheduler.GpuSuitability gpuFor(ChunkStatus status);
    }

    private ChunkStatusDag() {
    }

    /**
     * Construye los steps (sin registrar) para llevar {@code center} a
     * {@code target}, incluyendo la clausura transitiva de dependencias.
     *
     * @param center  chunk objetivo
     * @param target  status objetivo (ej. SURFACE, FULL)
     * @param pyramid GENERATION_PYRAMID o LOADING_PYRAMID
     * @param action  ejecucion real del step (delegada a vanilla en 1.2)
     * @param policy  lane + GPU por status
     */
    public static List<LaneScheduler.Step> build(ChunkPos center, ChunkStatus target,
                                                 ChunkPyramid pyramid,
                                                 StepAction action, PhasePolicy policy) {
        return build(center, target, pyramid, action, policy, null);
    }

    /**
     * Igual que {@link #build(ChunkPos, ChunkStatus, ChunkPyramid, StepAction, PhasePolicy)}
     * pero adjunta {@code onTargetComplete} al nodo del target (para saber cuando
     * el chunk llego al status objetivo).
     */
    public static List<LaneScheduler.Step> build(ChunkPos center, ChunkStatus target,
                                                 ChunkPyramid pyramid,
                                                 StepAction action, PhasePolicy policy,
                                                 Runnable onTargetComplete) {
        // 1) Clausura transitiva de nodos.
        Map<StepKey, ChunkStatus> nodes = new LinkedHashMap<>();
        Deque<StepKey> work = new ArrayDeque<>();
        StepKey root = new StepKey(center.toLong(), target.getIndex());
        nodes.put(root, target);
        work.add(root);

        while (!work.isEmpty()) {
            StepKey key = work.poll();
            ChunkStatus status = nodes.get(key);
            ChunkPos pos = unpack(key.chunkKey());
            ChunkStep step = pyramid.getStepTo(status);
            ChunkDependencies deps = step.accumulatedDependencies();
            int depCount = deps.size();
            for (int r = 0; r < depCount; r++) {
                ChunkStatus depStatus = deps.get(r);
                if (r == 0) {
                    addNode(nodes, work, pos, depStatus);
                } else {
                    for (int ox = -r; ox <= r; ox++) {
                        for (int oz = -r; oz <= r; oz++) {
                            if (Math.max(Math.abs(ox), Math.abs(oz)) != r) {
                                continue; // solo el anillo de Chebyshev r
                            }
                            addNode(nodes, work, new ChunkPos(pos.x + ox, pos.z + oz), depStatus);
                        }
                    }
                }
            }
        }

        // 2) Materializar los steps con sus dependencias.
        List<LaneScheduler.Step> steps = new ArrayList<>(nodes.size());
        for (Map.Entry<StepKey, ChunkStatus> entry : nodes.entrySet()) {
            StepKey key = entry.getKey();
            ChunkStatus status = entry.getValue();
            ChunkPos pos = unpack(key.chunkKey());
            ChunkStep step = pyramid.getStepTo(status);
            ChunkDependencies deps = step.accumulatedDependencies();

            LaneScheduler.Builder builder = LaneScheduler.Step.of(key)
                    .lane(policy.laneFor(status))
                    .gpu(policy.gpuFor(status))
                    .asyncCpuWork(() -> action.run(pos, status));
            if (onTargetComplete != null && key.equals(root)) {
                builder.onComplete(onTargetComplete);
            }

            int depCount = deps.size();
            for (int r = 0; r < depCount; r++) {
                ChunkStatus depStatus = deps.get(r);
                if (r == 0) {
                    builder.dependsOn(new StepKey(key.chunkKey(), depStatus.getIndex()));
                } else {
                    for (int ox = -r; ox <= r; ox++) {
                        for (int oz = -r; oz <= r; oz++) {
                            if (Math.max(Math.abs(ox), Math.abs(oz)) != r) {
                                continue;
                            }
                            ChunkPos q = new ChunkPos(pos.x + ox, pos.z + oz);
                            builder.dependsOn(new StepKey(q.toLong(), depStatus.getIndex()));
                        }
                    }
                }
            }
            steps.add(builder.build());
        }
        return steps;
    }

    private static void addNode(Map<StepKey, ChunkStatus> nodes, Deque<StepKey> work,
                                ChunkPos pos, ChunkStatus status) {
        StepKey key = new StepKey(pos.toLong(), status.getIndex());
        if (nodes.putIfAbsent(key, status) == null) {
            work.add(key);
        }
    }

    private static ChunkPos unpack(long chunkKey) {
        return new ChunkPos(ChunkPos.getX(chunkKey), ChunkPos.getZ(chunkKey));
    }
}
