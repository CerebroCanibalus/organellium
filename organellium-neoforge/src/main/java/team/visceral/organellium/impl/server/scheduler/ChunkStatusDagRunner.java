// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.2
//
// ADR 0006 paso 1.2 — runner del status DAG: construye el DAG para (center,
// target), lo registra en un LaneScheduler y lo despacha. Devuelve un future
// que completa cuando el chunk objetivo llega al status target.
//
// Todavia NO reemplaza el scheduling de vanilla (eso es el @Overwrite, segunda
// mitad de 1.2). Sirve para validar el DAG + la ejecucion real delegada.

package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.server.level.GeneratingChunkMap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import team.visceral.cytoplasm.scheduler.lane.GpuLane;
import team.visceral.cytoplasm.scheduler.lane.LaneScheduler;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * ADR 0006 paso 1.2 — runner del {@link ChunkStatusDag}.
 */
public final class ChunkStatusDagRunner {

    private ChunkStatusDagRunner() {
    }

    /**
     * Ejecuta el DAG para llevar {@code center} a {@code target}.
     *
     * @return future completado cuando el target alcanza su status; los
     *         generation refs se liberan justo antes de completar.
     */
    public static CompletableFuture<Void> run(GeneratingChunkMap chunkMap, ChunkPyramid pyramid,
                                              ChunkPos center, ChunkStatus target,
                                              ChunkStatusDag.PhasePolicy policy,
                                              Executor cpuExecutor, GpuLane gpuLane,
                                              team.visceral.cytoplasm.scheduler.lock.ChunkAreaLock areaLock) {
        int radius = pyramid.getStepTo(target).getAccumulatedRadiusOf(ChunkStatus.EMPTY);
        VanillaStepAction action = new VanillaStepAction(chunkMap, pyramid, center, radius, areaLock);

        LaneScheduler scheduler = new LaneScheduler(cpuExecutor, gpuLane);
        CompletableFuture<Void> done = new CompletableFuture<>();

        List<LaneScheduler.Step> steps = ChunkStatusDag.build(center, target, pyramid, action, policy,
                () -> {
                    // El target solo completa cuando TODA su clausura completo.
                    action.release();
                    done.complete(null);
                });
        for (LaneScheduler.Step step : steps) {
            scheduler.add(step);
        }
        scheduler.schedule();
        return done;
    }
}
