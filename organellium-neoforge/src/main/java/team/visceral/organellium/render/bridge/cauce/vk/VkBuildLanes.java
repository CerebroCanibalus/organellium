// [DELTA] (2026-10-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.vk;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.world.phys.Vec3;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.task.ChunkTask;
import net.vulkanmod.render.chunk.build.task.SortTransparencyTask;
import net.vulkanmod.render.chunk.build.thread.BuilderResources;
import team.visceral.organellium.render.bridge.cauce.scheduler.CauceLane;
import team.visceral.organellium.render.bridge.cauce.scheduler.CauceLaneExecutor;
import team.visceral.organellium.render.bridge.cauce.scheduler.CauceScheduler;

import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

/**
 * C1 de Cauce-V: los carriles de Cauce como ejecutor del meshing de Lenin.
 *
 * <p>Reapunta la <b>estructura</b> de {@code CauceChunkJobRouter} (que habla Embeddium) a
 * {@link ChunkTask} + {@link BuilderResources}:</p>
 * <ul>
 *   <li><b>Backpressure real</b>: se mira <code>inFlight</code> (encoladas + activas) contra
 *       <code>workers * factor</code> ANTES de admitir. Al rechazar, el llamante
 *       ({@code SectionGraph.scheduleRebuilds}) deja la seccion sucia y la reintenta el frame
 *       siguiente: es presion de vuelta de verdad, no una cola infinita.</li>
 *   <li><b>Prioridad por anillo</b>: IMPORTANT (dirty del jugador / primer build) &gt; NEAR
 *       (a menos de 2 chunks de la camara) &gt; NORMAL. Sustituye al booleano
 *       {@code highPriority} como UNICA clave.</li>
 *   <li><b>Cancelacion</b>: la del propio {@link ChunkTask} ({@code cancel()} antes de empezar y
 *       tras compilar) mas un descarte barato de la tarea ya cancelada al desencolar.</li>
 *   <li><b>Instrumento</b>: secciones/s, rechazos por backpressure, p99 aproximado de
 *       encolado-&gt;fin y tiempo medio por seccion.</li>
 * </ul>
 *
 * <p>No porta el {@code ChunkBuildContext} de Embeddium ni el {@code GlobalChunkBuildContext}:
 * en Vulkan el contexto es {@link BuilderResources}, uno por hilo, que es justo lo que ya hacia
 * {@code TaskDispatcher} con su pool de {@code Builder-i}.</p>
 */
public final class VkBuildLanes {

    private static final int LATENCY_BUCKETS = 8;
    private static final long[] BUCKET_UPPER_NANOS = {
            5_000_000L, 10_000_000L, 25_000_000L, 50_000_000L,
            100_000_000L, 250_000_000L, 1_000_000_000L, 5_000_000_000L
    };

    private final CauceScheduler scheduler = new CauceScheduler();
    private final Object resourcesLock = new Object();
    private final ObjectArrayList<BuilderResources> createdResources = new ObjectArrayList<>();
    private final ThreadLocal<BuilderResources> threadResources = new ThreadLocal<>();

    private final int buildWorkers;
    private final int buildInFlightLimit;
    private final int sortInFlightLimit;

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong completed = new AtomicLong();
    private final AtomicLong cancelled = new AtomicLong();
    private final AtomicLong failed = new AtomicLong();
    private final AtomicLong rejectedBackpressure = new AtomicLong();
    private final AtomicLong rejectedExecutor = new AtomicLong();
    private final AtomicLong buildNanos = new AtomicLong();
    private final AtomicLongArray latencyBuckets = new AtomicLongArray(LATENCY_BUCKETS);

    public VkBuildLanes(int buildWorkers) {
        this.buildWorkers = Math.max(1, buildWorkers);

        int factor = Math.max(1, CauceVkConfig.LANES_INFLIGHT_FACTOR);

        this.buildInFlightLimit = Math.max(this.buildWorkers * factor, 8);
        this.sortInFlightLimit = Math.max(CauceVkConfig.LANES_SORT_WORKERS * factor, 4);

        this.scheduler.start();
        this.scheduler.resize(CauceLane.BUILD, this.buildWorkers,
                Math.max(this.buildWorkers * 8, 64));
        this.scheduler.resize(CauceLane.SORT, Math.max(1, CauceVkConfig.LANES_SORT_WORKERS),
                Math.max(this.sortInFlightLimit * 4, 16));

        Initializer.LOGGER.info("[cauce] carriles vk ON: build_workers={} build_inflight={} sort_workers={} sort_inflight={}",
                this.buildWorkers, this.buildInFlightLimit,
                this.scheduler.workers(CauceLane.SORT), this.sortInFlightLimit);

        CauceVkStats.register(this::statsAndReset);
    }

    public int workers() {
        return this.buildWorkers;
    }

    /**
     * Admite o rechaza una tarea. Rechazar es la senal de presion de vuelta: el llamante
     * reintenta el frame siguiente con la seccion todavia sucia.
     */
    public boolean submit(ChunkTask task) {
        if (task == null) {
            return false;
        }

        CauceLane lane = task instanceof SortTransparencyTask ? CauceLane.SORT : CauceLane.BUILD;
        int inFlight = this.scheduler.inFlight(lane);
        int limit = lane == CauceLane.BUILD ? this.buildInFlightLimit : this.sortInFlightLimit;

        if (inFlight >= limit) {
            this.rejectedBackpressure.incrementAndGet();
            return false;
        }

        CauceLaneExecutor.Priority priority = priorityOf(task);
        task.scheduledNanos = System.nanoTime();

        try {
            this.scheduler.submit(lane, () -> execute(task), priority);
        } catch (RejectedExecutionException e) {
            this.rejectedExecutor.incrementAndGet();
            return false;
        }

        this.submitted.incrementAndGet();

        return true;
    }

    private void execute(ChunkTask task) {
        BuilderResources resources = acquireResources();
        long start = System.nanoTime();

        try {
            task.markStarted();
            ChunkTask.Result result = task.runTask(resources);

            if (result == ChunkTask.Result.CANCELLED) {
                this.cancelled.incrementAndGet();
            } else {
                this.completed.incrementAndGet();
                recordLatency(start - task.scheduledNanos);
            }
        } catch (Throwable t) {
            this.failed.incrementAndGet();
            Initializer.LOGGER.error("[cauce] fallo el build de la seccion {} {} {}",
                    task.getSection().xOffset(), task.getSection().yOffset(), task.getSection().zOffset(), t);
        } finally {
            this.buildNanos.addAndGet(System.nanoTime() - start);
        }
    }

    private BuilderResources acquireResources() {
        BuilderResources resources = this.threadResources.get();

        if (resources != null) {
            return resources;
        }

        resources = new BuilderResources();
        this.threadResources.set(resources);

        synchronized (this.resourcesLock) {
            this.createdResources.add(resources);
        }

        return resources;
    }

    private static CauceLaneExecutor.Priority priorityOf(ChunkTask task) {
        if (task.highPriority) {
            return CauceLaneExecutor.Priority.IMPORTANT;
        }

        RenderSection section = task.getSection();
        Vec3 camera = WorldRenderer.getCameraPos();

        if (camera != null) {
            double dx = (section.xOffset() + 8) - camera.x;
            double dz = (section.zOffset() + 8) - camera.z;

            // Anillo NEAR = 2 chunks: lo que el jugador va a ver primero. (o_o)
            if (dx * dx + dz * dz <= 1024.0d) {
                return CauceLaneExecutor.Priority.NEAR;
            }
        }

        return CauceLaneExecutor.Priority.NORMAL;
    }

    private void recordLatency(long nanos) {
        if (nanos < 0L) {
            return;
        }

        for (int i = 0; i < LATENCY_BUCKETS; i++) {
            if (nanos <= BUCKET_UPPER_NANOS[i]) {
                this.latencyBuckets.incrementAndGet(i);
                return;
            }
        }

        this.latencyBuckets.incrementAndGet(LATENCY_BUCKETS - 1);
    }

    /** Aproximacion de p99: cota superior del primer cubo que acumula el 99 %. */
    private long p99UpperNanos(long total) {
        if (total <= 0L) {
            return 0L;
        }

        long threshold = (long) Math.ceil(total * 0.99d);
        long accumulated = 0L;

        for (int i = 0; i < LATENCY_BUCKETS; i++) {
            accumulated += this.latencyBuckets.get(i);

            if (accumulated >= threshold) {
                return BUCKET_UPPER_NANOS[i];
            }
        }

        return BUCKET_UPPER_NANOS[LATENCY_BUCKETS - 1];
    }

    public boolean isIdle() {
        return this.scheduler.inFlight(CauceLane.BUILD) == 0
                && this.scheduler.inFlight(CauceLane.SORT) == 0;
    }

    public int inFlight() {
        return this.scheduler.inFlight(CauceLane.BUILD) + this.scheduler.inFlight(CauceLane.SORT);
    }

    /** Cabe una tarea de build ahora? Se consulta ANTES de crear la region (que es lo caro). (o_o) */
    public boolean canAccept() {
        return this.scheduler.inFlight(CauceLane.BUILD) < this.buildInFlightLimit;
    }

    /** Los builder de cada hilo, para el overlay de profiling. */
    public BuilderResources[] resourcesSnapshot() {
        synchronized (this.resourcesLock) {
            return this.createdResources.toArray(new BuilderResources[0]);
        }
    }

    public void shutdown() {
        this.scheduler.shutdown();
        this.scheduler.awaitTermination(CauceLane.BUILD, 2L, TimeUnit.SECONDS);
        this.scheduler.awaitTermination(CauceLane.SORT, 2L, TimeUnit.SECONDS);

        synchronized (this.resourcesLock) {
            // Los builders son memoria off-heap: hay que devolverla al descargar el mundo. (u_u)
            this.createdResources.forEach(BuilderResources::close);
            this.createdResources.clear();
        }

        this.threadResources.remove();
    }

    private String statsAndReset() {
        long done = this.completed.get();
        long p99 = p99UpperNanos(done);
        long nanos = this.buildNanos.getAndSet(0L);
        long builds = done + this.cancelled.get() + this.failed.get();

        String line = String.format(
                "[cauce] carriles=on build_workers=%d en_vuelo=%d enviadas=%d secciones=%d canceladas=%d fallos=%d "
                        + "bp=%d rechazo_exec=%d p99_ms=<=%.1f ms_build=%.3f",
                this.buildWorkers, inFlight(), this.submitted.getAndSet(0L), done,
                this.cancelled.getAndSet(0L), this.failed.getAndSet(0L),
                this.rejectedBackpressure.getAndSet(0L), this.rejectedExecutor.getAndSet(0L),
                p99 * 1.0e-6d, builds == 0 ? 0.0d : (nanos * 1.0e-6d) / builds);

        this.completed.set(0L);
        this.buildNanos.set(0L);

        for (int i = 0; i < LATENCY_BUCKETS; i++) {
            this.latencyBuckets.set(i, 0L);
        }

        return line;
    }
}