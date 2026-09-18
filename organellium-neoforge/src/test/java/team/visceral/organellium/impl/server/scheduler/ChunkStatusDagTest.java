// [DELTA] Organellium (2026-09-18) - Module: neoforge - ADR 0006 paso 1.1
package team.visceral.organellium.impl.server.scheduler;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkDependencies;
import net.minecraft.world.level.chunk.status.ChunkPyramid;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.Test;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;
import team.visceral.cytoplasm.scheduler.lane.LaneScheduler;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR 0006 paso 1.1 — forma del DAG de status (reutiliza el ChunkPyramid vanilla).
 */
class ChunkStatusDagTest {

    // Bootstrap de MC ANTES de tocar ChunkPyramid: ChunkStatus.<clinit> registra en
    // BuiltInRegistries, y si se toca antes de bootStrap() la clase queda
    // permanentemente envenenada ("Could not initialize class BuiltInRegistries"),
    // arrastrando a TODOS los demas tests del JVM (los GPU bootstrapean despues).
    static {
        net.minecraft.SharedConstants.tryDetectVersion();
        net.minecraft.server.Bootstrap.bootStrap();
    }

    private static final ChunkPyramid PYRAMID = ChunkPyramid.GENERATION_PYRAMID;

    private static final ChunkStatusDag.PhasePolicy POLICY = new ChunkStatusDag.PhasePolicy() {
        @Override
        public AsyncTask.Lane laneFor(ChunkStatus status) {
            return AsyncTask.Lane.BUILD;
        }

        @Override
        public LaneScheduler.GpuSuitability gpuFor(ChunkStatus status) {
            return status == ChunkStatus.NOISE
                    ? LaneScheduler.GpuSuitability.PREFERRED
                    : LaneScheduler.GpuSuitability.NEVER;
        }
    };

    private static final ChunkStatusDag.StepAction NOOP =
            (pos, status) -> java.util.concurrent.CompletableFuture.completedFuture(null);

    private static Map<ChunkStatusDag.StepKey, LaneScheduler.Step> buildIndexed(
            ChunkPos center, ChunkStatus target) {
        List<LaneScheduler.Step> steps =
                ChunkStatusDag.build(center, target, PYRAMID, NOOP, POLICY);
        Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map = new HashMap<>();
        for (LaneScheduler.Step s : steps) {
            map.put((ChunkStatusDag.StepKey) s.key(), s);
        }
        return map;
    }

    private static Set<Object> depsOf(Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map,
                                      ChunkPos pos, ChunkStatus status) {
        LaneScheduler.Step s = map.get(new ChunkStatusDag.StepKey(pos.toLong(), status.getIndex()));
        assertTrue(s != null, "falta nodo " + pos + " " + status);
        return new HashSet<>(s.deps());
    }

    @Test
    void dagIsClosed() {
        Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map = buildIndexed(new ChunkPos(0, 0), ChunkStatus.SURFACE);

        // Todo dep referenciado debe existir como nodo (si no, el step queda bloqueado).
        for (LaneScheduler.Step s : map.values()) {
            for (Object dep : s.deps()) {
                assertTrue(map.containsKey(dep), "dep sin nodo: " + dep + " (de " + s.key() + ")");
            }
        }
        assertTrue(map.containsKey(new ChunkStatusDag.StepKey(new ChunkPos(0, 0).toLong(),
                ChunkStatus.SURFACE.getIndex())), "falta el root SURFACE");
    }

    @Test
    void surfaceRequiresParentAndNeighborsPerPyramid() {
        Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map = buildIndexed(new ChunkPos(0, 0), ChunkStatus.SURFACE);
        ChunkDependencies d = PYRAMID.getStepTo(ChunkStatus.SURFACE).accumulatedDependencies();

        // r=0: el propio chunk en el status padre.
        assertEquals(ChunkStatus.NOISE, d.get(0), "SURFACE r=0 debe ser el padre NOISE");
        assertTrue(depsOf(map, new ChunkPos(0, 0), ChunkStatus.SURFACE)
                .contains(new ChunkStatusDag.StepKey(new ChunkPos(0, 0).toLong(), d.get(0).getIndex())));

        // r=1: vecino directo al status de r=1 (BIOMES).
        assertTrue(depsOf(map, new ChunkPos(0, 0), ChunkStatus.SURFACE)
                .contains(new ChunkStatusDag.StepKey(new ChunkPos(1, 0).toLong(), d.get(1).getIndex())));

        // r=8: vecino lejano (STRUCTURE_STARTS).
        assertTrue(depsOf(map, new ChunkPos(0, 0), ChunkStatus.SURFACE)
                .contains(new ChunkStatusDag.StepKey(new ChunkPos(8, 0).toLong(), d.get(8).getIndex())));
    }

    @Test
    void dependenciesAreAlwaysLowerStatus() {
        Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map = buildIndexed(new ChunkPos(0, 0), ChunkStatus.FULL);
        for (Map.Entry<ChunkStatusDag.StepKey, LaneScheduler.Step> e : map.entrySet()) {
            int nodeStatus = e.getKey().statusIndex();
            for (Object dep : e.getValue().deps()) {
                ChunkStatusDag.StepKey dk = (ChunkStatusDag.StepKey) dep;
                assertTrue(dk.statusIndex() < nodeStatus,
                        "dep con status >= nodo (ciclo): " + dk + " -> " + e.getKey());
            }
        }
    }

    @Test
    void emptyHasNoDependencies() {
        Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map = buildIndexed(new ChunkPos(0, 0), ChunkStatus.SURFACE);
        Set<Object> emptyDeps = depsOf(map, new ChunkPos(0, 0), ChunkStatus.EMPTY);
        assertTrue(emptyDeps.isEmpty(), "EMPTY es la base del DAG");
    }

    @Test
    void noiseStepIsGpuPreferredAndFeaturesIsNot() {
        Map<ChunkStatusDag.StepKey, LaneScheduler.Step> map = buildIndexed(new ChunkPos(0, 0), ChunkStatus.FEATURES);
        LaneScheduler.Step noise = map.get(new ChunkStatusDag.StepKey(new ChunkPos(0, 0).toLong(),
                ChunkStatus.NOISE.getIndex()));
        LaneScheduler.Step features = map.get(new ChunkStatusDag.StepKey(new ChunkPos(0, 0).toLong(),
                ChunkStatus.FEATURES.getIndex()));
        assertTrue(noise != null && noise.gpu() == LaneScheduler.GpuSuitability.PREFERRED);
        assertTrue(features != null && features.gpu() == LaneScheduler.GpuSuitability.NEVER,
                "FEATURES no debe ir a GPU (escribe a vecinos)");
    }

    @Test
    void fullTargetIncludesMoreNodesThanSurface() {
        int surface = buildIndexed(new ChunkPos(0, 0), ChunkStatus.SURFACE).size();
        int full = buildIndexed(new ChunkPos(0, 0), ChunkStatus.FULL).size();
        assertTrue(full > surface, "FULL exige mas nodos que SURFACE (full=" + full + " surface=" + surface + ")");
    }

    @Test
    void schedulerDrivesDagToTargetCompletion() {
        ChunkPos center = new ChunkPos(0, 0);
        java.util.concurrent.atomic.AtomicBoolean targetDone =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger executed =
                new java.util.concurrent.atomic.AtomicInteger(0);
        ChunkStatusDag.StepAction counting = (pos, status) -> {
            executed.incrementAndGet();
            return java.util.concurrent.CompletableFuture.completedFuture(null);
        };

        List<LaneScheduler.Step> steps = ChunkStatusDag.build(center, ChunkStatus.SURFACE, PYRAMID,
                counting, POLICY, () -> targetDone.set(true));
        LaneScheduler scheduler = new LaneScheduler(Runnable::run, null);
        for (LaneScheduler.Step step : steps) {
            scheduler.add(step);
        }

        scheduler.schedule();

        assertTrue(targetDone.get(), "el callback del target debe dispararse");
        assertTrue(scheduler.allDone(), "todo el DAG debe completar");
        assertEquals(steps.size(), executed.get(), "cada nodo se ejecuta exactamente una vez");
    }
}
