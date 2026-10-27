// [DELTA] Organellium (2026-09-18) - Module: cytoplasm
package team.visceral.cytoplasm.scheduler.lane;

import org.junit.jupiter.api.Test;
import team.visceral.cytoplasm.scheduler.executor.AsyncTask;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ADR 0006 — contrato del scheduler heterogeneo CPU+GPU.
 */
class LaneSchedulerTest {

    /** Executor inline: el trabajo CPU corre en el hilo que despacha (determinista). */
    private static final Executor DIRECT = Runnable::run;

    /** Doble de prueba de la lane GPU con futures controlados por el test. */
    static final class ManualGpuLane implements GpuLane {
        boolean available = true;
        boolean throwOnSubmit = false;
        int gpuWorkInvocations = 0;
        final List<CompletableFuture<Void>> pending = new ArrayList<>();
        final List<Object> submittedKeys = new ArrayList<>();

        @Override
        public boolean isAvailable() {
            return available;
        }

        @Override
        public CompletableFuture<Void> submit(Object key, int priority,
                                              Supplier<CompletableFuture<Void>> gpuWork) {
            if (throwOnSubmit) {
                throw new IllegalStateException("gpu no usable");
            }
            submittedKeys.add(key);
            gpuWorkInvocations++;
            CompletableFuture<Void> f = gpuWork.get(); // encola en el "device"
            pending.add(f);
            return f;
        }

        void completeLast() {
            pending.get(pending.size() - 1).complete(null);
        }

        void failLast(Throwable t) {
            pending.get(pending.size() - 1).completeExceptionally(t);
        }
    }

    private static LaneScheduler newScheduler(ManualGpuLane gpu) {
        return new LaneScheduler(DIRECT, gpu);
    }

    @Test
    void respectsDependencies() {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        LaneScheduler s = newScheduler(null);
        s.add(LaneScheduler.Step.of("A").cpuWork(() -> order.add("A")).build());
        s.add(LaneScheduler.Step.of("B").dependsOn("A").cpuWork(() -> order.add("B")).build());

        s.schedule();

        assertEquals(List.of("A", "B"), order);
        assertTrue(s.allDone());
        assertEquals(0, s.pendingCount());
    }

    @Test
    void priorityOrdersReadyStepsDescending() {
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        LaneScheduler s = newScheduler(null);
        s.add(LaneScheduler.Step.of("low").priority(1).cpuWork(() -> order.add("low")).build());
        s.add(LaneScheduler.Step.of("high").priority(10).cpuWork(() -> order.add("high")).build());

        s.schedule();

        assertEquals(List.of("high", "low"), order);
    }

    @Test
    void gpuLaneUsedWhenAvailable() {
        ManualGpuLane gpu = new ManualGpuLane();
        LaneScheduler s = newScheduler(gpu);
        int[] cpuRuns = {0};
        s.add(LaneScheduler.Step.of("G")
                .lane(AsyncTask.Lane.GPU)
                .gpu(LaneScheduler.GpuSuitability.PREFERRED)
                .gpuWork(() -> new CompletableFuture<>())
                .cpuWork(() -> cpuRuns[0]++)
                .build());

        s.schedule();

        assertEquals(1, gpu.gpuWorkInvocations, "gpuWork debe invocarse");
        assertEquals(0, cpuRuns[0], "cpuWork NO debe correr si GPU esta disponible");
        assertEquals(1, s.gpuDispatched());
        assertFalse(s.isDone("G"), "el step GPU sigue en vuelo");

        gpu.completeLast();
        assertTrue(s.isDone("G"), "al completar el future GPU el step queda done");
        assertTrue(s.allDone());
    }

    @Test
    void fallsBackToCpuWhenGpuUnavailable() {
        ManualGpuLane gpu = new ManualGpuLane();
        gpu.available = false;
        LaneScheduler s = newScheduler(gpu);
        int[] cpuRuns = {0};
        s.add(LaneScheduler.Step.of("G")
                .gpu(LaneScheduler.GpuSuitability.PREFERRED)
                .gpuWork(() -> new CompletableFuture<>())
                .cpuWork(() -> cpuRuns[0]++)
                .build());

        s.schedule();

        assertEquals(0, gpu.gpuWorkInvocations);
        assertEquals(1, cpuRuns[0]);
        assertTrue(s.isDone("G"));
    }

    @Test
    void fallsBackToCpuWhenGpuThrowsSynchronously() {
        ManualGpuLane gpu = new ManualGpuLane();
        gpu.throwOnSubmit = true;
        LaneScheduler s = newScheduler(gpu);
        int[] cpuRuns = {0};
        s.add(LaneScheduler.Step.of("G")
                .gpu(LaneScheduler.GpuSuitability.OPTIONAL)
                .gpuWork(() -> new CompletableFuture<>())
                .cpuWork(() -> cpuRuns[0]++)
                .build());

        s.schedule();

        assertEquals(1, cpuRuns[0]);
        assertEquals(1, s.gpuFallbacks());
        assertTrue(s.isDone("G"));
    }

    @Test
    void fallsBackToCpuWhenGpuFailsAsynchronously() {
        ManualGpuLane gpu = new ManualGpuLane();
        LaneScheduler s = newScheduler(gpu);
        int[] cpuRuns = {0};
        s.add(LaneScheduler.Step.of("G")
                .gpu(LaneScheduler.GpuSuitability.OPTIONAL)
                .gpuWork(() -> new CompletableFuture<>())
                .cpuWork(() -> cpuRuns[0]++)
                .build());

        s.schedule();
        assertEquals(0, cpuRuns[0]);

        gpu.failLast(new RuntimeException("device lost"));

        assertEquals(1, cpuRuns[0], "GPU fallo asincrono -> CPU fallback");
        assertEquals(1, s.gpuFallbacks());
        assertTrue(s.isDone("G"));
    }

    @Test
    void gpuDoesNotBlockIndependentCpuStep() {
        ManualGpuLane gpu = new ManualGpuLane();
        LaneScheduler s = newScheduler(gpu);
        int[] cpuRuns = {0};
        s.add(LaneScheduler.Step.of("G")
                .gpu(LaneScheduler.GpuSuitability.PREFERRED)
                .gpuWork(() -> new CompletableFuture<>())
                .cpuWork(() -> cpuRuns[0]++)
                .build());
        s.add(LaneScheduler.Step.of("C")
                .lane(AsyncTask.Lane.BUILD)
                .cpuWork(() -> cpuRuns[0]++)
                .build());

        s.schedule();

        assertTrue(s.isDone("C"), "el step CPU no debe esperar al GPU");
        assertFalse(s.isDone("G"), "el GPU sigue en vuelo");
        assertEquals(1, cpuRuns[0]);

        gpu.completeLast();
        assertTrue(s.allDone());
    }

    @Test
    void dependentDispatchesWhenGpuCompletes() {
        ManualGpuLane gpu = new ManualGpuLane();
        LaneScheduler s = newScheduler(gpu);
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        s.add(LaneScheduler.Step.of("G")
                .gpu(LaneScheduler.GpuSuitability.PREFERRED)
                .gpuWork(() -> new CompletableFuture<>())
                .cpuWork(() -> order.add("G-cpu"))
                .build());
        s.add(LaneScheduler.Step.of("D")
                .dependsOn("G")
                .cpuWork(() -> order.add("D"))
                .build());

        s.schedule();
        assertEquals(List.of(), order, "D espera al GPU");

        gpu.completeLast();

        assertEquals(List.of("D"), order, "al completar GPU se despacha el dependiente");
        assertTrue(s.allDone());
    }

    @Test
    void independentGpuStepsAreSubmittedToLane() {
        ManualGpuLane gpu = new ManualGpuLane();
        LaneScheduler s = newScheduler(gpu);
        for (int i = 0; i < 3; i++) {
            s.add(LaneScheduler.Step.of("g" + i)
                    .gpu(LaneScheduler.GpuSuitability.PREFERRED)
                    .gpuWork(() -> new CompletableFuture<>())
                    .build());
        }

        s.schedule();

        assertEquals(3, gpu.submittedKeys.size());
        assertEquals(3, s.gpuDispatched());
        assertEquals(3, s.pendingCount());
        for (CompletableFuture<Void> f : List.copyOf(gpu.pending)) {
            f.complete(null);
        }
        assertTrue(s.allDone());
    }

    @Test
    void asyncCpuWorkCompletesWhenFutureResolves() {
        LaneScheduler s = newScheduler(null);
        CompletableFuture<Void> work = new CompletableFuture<>();
        List<String> order = Collections.synchronizedList(new ArrayList<>());
        s.add(LaneScheduler.Step.of("A")
                .asyncCpuWork(() -> work)
                .build());
        s.add(LaneScheduler.Step.of("B").dependsOn("A").cpuWork(() -> order.add("B")).build());

        s.schedule();

        assertFalse(s.isDone("A"), "async CPU sigue en vuelo");
        assertEquals(List.of(), order, "B espera al async");

        work.complete(null);

        assertTrue(s.isDone("A"));
        assertEquals(List.of("B"), order, "al completar el async se despacha B");
        assertTrue(s.allDone());
    }

    @Test
    void asyncCpuWorkDoesNotBlockOtherSteps() {
        LaneScheduler s = newScheduler(null);
        int[] syncRuns = {0};
        s.add(LaneScheduler.Step.of("async").asyncCpuWork(CompletableFuture::new).build());
        s.add(LaneScheduler.Step.of("sync").cpuWork(() -> syncRuns[0]++).build());

        s.schedule();

        assertTrue(s.isDone("sync"), "el step sync no espera al async");
        assertFalse(s.isDone("async"));
        assertEquals(1, syncRuns[0]);
    }

    @Test
    void perLaneExecutorRoutesStepsToTheirLane() {
        List<String> routed = Collections.synchronizedList(new ArrayList<>());
        Executor buildExec = command -> {
            routed.add("BUILD");
            command.run();
        };
        Executor serialExec = command -> {
            routed.add("SERIAL");
            command.run();
        };
        LaneScheduler s = new LaneScheduler(buildExec,
                java.util.Map.of(AsyncTask.Lane.UPLOAD, serialExec), null);
        s.add(LaneScheduler.Step.of("a").lane(AsyncTask.Lane.BUILD).cpuWork(() -> {
        }).build());
        s.add(LaneScheduler.Step.of("b").lane(AsyncTask.Lane.UPLOAD).cpuWork(() -> {
        }).build());

        s.schedule();

        assertTrue(routed.contains("BUILD"), "lane BUILD usa el default");
        assertTrue(routed.contains("SERIAL"), "lane UPLOAD usa su executor dedicado");
        assertTrue(s.allDone());
    }
}
