package net.vulkanmod.render.chunk.build;

import com.google.common.collect.Queues;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.ChunkArea;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.buffer.DrawBuffers;
import net.vulkanmod.render.chunk.build.task.ChunkTask;
import net.vulkanmod.render.chunk.build.task.CompileResult;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.chunk.build.thread.BuilderResources;
import net.vulkanmod.render.optimization.AdaptiveChunkUploadBudget;
import net.vulkanmod.render.profiling.ChunkBuildStats;
import net.vulkanmod.render.vertex.TerrainRenderType;
import team.visceral.organellium.render.bridge.cauce.vk.CauceVkConfig;
import team.visceral.organellium.render.bridge.cauce.vk.VkBuildLanes;
import team.visceral.organellium.render.chunk.compile.executor.PresupuestoMallas;

import org.jetbrains.annotations.Nullable;

import java.util.Queue;
import java.util.concurrent.locks.LockSupport;

public class TaskDispatcher {
    private static final int MAX_PENDING_COMPILE_RESULTS = 128;
    private final Queue<CompileResult> compileResults = Queues.newLinkedBlockingDeque();

    // [DELTA] LUMINA PERF (2026-12-03) **EL CARRIL DEL JUGADOR.**
    //
    // MEDIDO en la partida del General: al quitar una antorcha la luz del campo se apaga en 0
    // frames (`[OrganelliumField] ... horneado en 0 frame(s)`) pero la malla vieja sigue pintando
    // su lightmap y tarda en irse. El `[rebuild]` daba `p50=6835 ms` y en los picos la cola de
    // subidas tenia `pendientes=1211..1634`: el resultado del bloque que toco el jugador entraba
    // DETRAS de toda la cola de carga del mundo y se drenaba a ~200/s (deadline de 3 ms por
    // frame) => 6-8 s. El mesher ya prioriza el ENCOLADO (`PLAYER_FIRST`); lo que faltaba era
    // priorizar la SUBIDA, que es el otro extremo de la tuberia. (o_-)
    private final Queue<CompileResult> playerResults = Queues.newConcurrentLinkedQueue();

    /** Tope del carril del jugador: un `fill` toca muchas secciones y no puede crecer sin freno. (o_-) */
    private static final int MAX_PLAYER_RESULTS = 512;

    public final ThreadBuilderPack fixedBuffers;

    private volatile boolean stopThreads;
    private Thread[] threads;
    private BuilderResources[] resources;
    private int idleThreads;
    private final Queue<ChunkTask> highPriorityTasks = Queues.newConcurrentLinkedQueue();
    private final Queue<ChunkTask> lowPriorityTasks = Queues.newConcurrentLinkedQueue();

    // [DELTA] (2026-10-28) Cauce-V C1: ejecutor alternativo (carriles). null = pool clasico. (o_o)
    private volatile VkBuildLanes lanes;

    public TaskDispatcher() {
        this.fixedBuffers = new ThreadBuilderPack();

        this.stopThreads = true;
    }

    public void createThreads() {
        int n = Math.max((Runtime.getRuntime().availableProcessors() - 1) / 2, 1);
        createThreads(n);
    }

    public void createThreads(int n) {
        if(!this.stopThreads) {
            this.stopThreads();
        }

        this.stopThreads = false;

        if(this.resources != null) {
            closeResources(this.resources);
        }

        // [DELTA] (2026-10-28) Cauce-V C1: con carriles, el pool de hilos es el de Cauce
        // (CauceLaneExecutor) y no se crean los Builder-i. Sin bandera, exactamente lo de antes. (^_^)
        if (CauceVkConfig.LANES) {
            if (this.lanes != null) {
                this.lanes.shutdown();
            }

            int workers = CauceVkConfig.LANES_BUILD_WORKERS > 0 ? CauceVkConfig.LANES_BUILD_WORKERS : Math.max(1, n);

            this.threads = null;
            this.resources = null;
            this.idleThreads = 1;
            this.lanes = new VkBuildLanes(workers);

            return;
        }

        this.threads = new Thread[n];
        this.resources = new BuilderResources[n];

        for (int i = 0; i < n; i++) {
            BuilderResources builderResources = new BuilderResources();
            Thread thread = new Thread(() -> runTaskThread(builderResources),
                    "Builder-" + i);
            thread.setPriority(Thread.MIN_PRIORITY);

            this.threads[i] = thread;
            this.resources[i] = builderResources;
            thread.start();
        }
    }

    private void runTaskThread(BuilderResources builderResources) {
        while(!this.stopThreads) {
            ChunkTask task = this.pollTask();

            if(task == null)
                synchronized (this) {
                    try {
                        this.idleThreads++;
                        this.wait();
                    } catch (InterruptedException e) {
                        throw new RuntimeException(e);
                    }
                    this.idleThreads--;
                }

            if(task == null)
                continue;

            task.markStarted();
            try {
                task.runTask(builderResources);
            } catch (Throwable t) {
                // [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): una tarea que lanza mataba al hilo
                // Builder sin rastro (las mallas dejaban de construirse). Se registra y sigue. (x_x)
                Initializer.LOGGER.error("[build] fallo la tarea de seccion; el hilo sigue", t);
            }
        }
    }

    public void schedule(ChunkTask chunkTask) {
        scheduleTask(chunkTask);
    }

    /**
     * [DELTA] (2026-10-28) Cauce-V C1: devuelve false cuando la presion de vuelta rechaza la tarea
     * (la seccion sigue sucia y se reintenta el frame siguiente). Sin carriles siempre true.
     */
    public boolean scheduleTask(ChunkTask chunkTask) {
        if(chunkTask == null)
            return false;

        VkBuildLanes lanes = this.lanes;

        if (lanes != null) {
            return lanes.submit(chunkTask);
        }

        if (chunkTask.highPriority) {
            this.highPriorityTasks.offer(chunkTask);
        } else {
            this.lowPriorityTasks.offer(chunkTask);
        }

        synchronized (this) {
            this.notify();
        }

        return true;
    }

    @Nullable
    private ChunkTask pollTask() {
        ChunkTask task = this.highPriorityTasks.poll();

        if(task == null)
            task = this.lowPriorityTasks.poll();

        return task;
    }

    public void stopThreads() {
        // [DELTA] (2026-10-28) Cauce-V C1: los carriles se apagan y se esperan antes de soltar
        // los builder de cada hilo (memoria off-heap). (u_u)
        VkBuildLanes lanes = this.lanes;
        this.lanes = null;

        if (lanes != null) {
            lanes.shutdown();
        }

        if(this.stopThreads)
            return;

        this.stopThreads = true;

        synchronized (this) {
            this.notifyAll();
        }

        if (this.threads != null) {
            for (Thread thread : this.threads) {
                try {
                    thread.join();
                } catch (InterruptedException e) {
                    throw new RuntimeException(e);
                }
            }
        }

        this.clearBatchQueue();
        closeResources(this.resources);
        this.fixedBuffers.closeAll();
        this.resources = null;
        this.threads = null;

    }

    private static void closeResources(BuilderResources[] resourcesArray) {
        if (resourcesArray == null) {
            return;
        }

        for (BuilderResources resources : resourcesArray) {
            if (resources != null) {
                resources.close();
            }
        }
    }

    public boolean updateSections() {
        // [DELTA] (2026-10-29) El tick de frame de la sonda [draw]: UNA vez por frame. (o_o)
        net.vulkanmod.render.profiling.DrawStats.frame();

        // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): la subida del catalogo de cubos usa la cola de
        // transferencia de este frame; tiene que encolarse ANTES de `UploadManager.submitUploads`.
        team.visceral.organellium.render.tamiz.MesherGpu.sincronizarTabla();

        // [DELTA] (2026-10-28) Puerta 1 del track de render: la ventana de [build]/[sort] se cierra
        // aqui porque este es el unico sitio que corre una vez por frame en el hilo de render. (o_o)
        ChunkBuildStats.maybeLog();

        CompileResult result;
        boolean flag = false;
        int uploadsThisFrame = 0;
        int maxUploadsPerFrame = this.getMaxUploadsPerFrame();
        int pendingUploads = this.compileResults.size() + this.playerResults.size();
        // [DELTA] MEMORIA (2026-12-12): UNA muestra por frame para el techo adaptativo de mallas
        // (pico reciente con decaimiento, ver `PresupuestoMallas`). (o_-)
        PresupuestoMallas.muestra(pendingUploads, maxUploadsPerFrame);
        long uploadStartNanos = System.nanoTime();
        long uploadTimeBudgetNanos = Initializer.CONFIG.adaptiveChunkUploads
                ? AdaptiveChunkUploadBudget.uploadTimeBudgetNanos(pendingUploads)
                : Long.MAX_VALUE;

        // [DELTA] (2026-10-29) Los presupuestos EFECTIVOS del frame, para poder ver si la subida
        // adaptativa se esta estrangulando a si misma cuando hay atraso. (o_O)
        ChunkBuildStats.noteBudgets(maxUploadsPerFrame, pendingUploads,
                AdaptiveChunkUploadBudget.lastRebuildBudget(), AdaptiveChunkUploadBudget.lastFrameMs());

        while(uploadsThisFrame < maxUploadsPerFrame && (result = this.pollResult()) != null) {
            // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): un resultado GPU encolado no cambia el mundo
            // todavia; solo marca el flag cuando la seccion queda aplicada. (o_-)
            if (doSectionUpdate(result)) {
                flag = true;
            }
            uploadsThisFrame++;

            if (uploadsThisFrame > 0 && System.nanoTime() - uploadStartNanos >= uploadTimeBudgetNanos) {
                break;
            }
        }

        return flag;
    }

    private int getMaxUploadsPerFrame() {
        int configuredUploads = Initializer.CONFIG.chunkUploadsPerFrame;
        return Initializer.CONFIG.adaptiveChunkUploads
                ? AdaptiveChunkUploadBudget.chooseBudget(configuredUploads,
                        this.compileResults.size() + this.playerResults.size())
                : clampMaxUploadsPerFrame(configuredUploads);
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03): el carril del jugador se vacia ANTES que la cola normal.
     * Con la cola de carga del mundo llena (1.200+ subidas) el cambio del jugador entraba detras
     * y tardaba 6-8 s en verse. (o_-)
     */
    private CompileResult pollResult() {
        CompileResult result = this.playerResults.poll();
        return result != null ? result : this.compileResults.poll();
    }

    public static int clampMaxUploadsPerFrame(int uploadsPerFrame) {
        return Math.max(1, Math.min(16, uploadsPerFrame));
    }

    public void scheduleSectionUpdate(CompileResult compileResult) {
        // [DELTA] LUMINA PERF (2026-12-03): el resultado de una seccion que toco el jugador va al
        // carril prioritario y NO espera a que baje la cola normal (ver `playerResults`). (o_-)
        if (compileResult.fromPlayer && this.playerResults.size() < MAX_PLAYER_RESULTS) {
            this.playerResults.add(compileResult);
            return;
        }

        while (!this.stopThreads && this.compileResults.size() >= MAX_PENDING_COMPILE_RESULTS) {
            LockSupport.parkNanos(1_000_000L);
        }

        if (this.stopThreads) {
            compileResult.releaseBuffers();
            return;
        }

        this.compileResults.add(compileResult);
    }

    private boolean doSectionUpdate(CompileResult compileResult) {
        if (!compileResult.matchesCurrentSection()) {
            compileResult.releaseBuffers();
            return false;
        }

        RenderSection section = compileResult.renderSection;

        // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): un resultado con extraccion GPU no sube
        // vertices (no los tiene): va a `MesherGpu` y se aplica cuando el compute devuelve el
        // contador. Solo las secciones vacias (0 quads) se aplican aqui mismo. (o_-)
        if (compileResult.extraccionGpu != null) {
            return team.visceral.organellium.render.tamiz.MesherGpu.recibir(compileResult);
        }
        team.visceral.organellium.render.tamiz.MesherGpu.olvidar(section);
        ChunkArea renderArea = section.getChunkArea();
        DrawBuffers drawBuffers = renderArea.getDrawBuffers();

        if(compileResult.fullUpdate) {
            boolean firstBuild = !section.isCompiled();
            var renderLayers = compileResult.renderedLayers;
            for(TerrainRenderType renderType : TerrainRenderType.VALUES) {
                UploadBuffer uploadBuffer = renderLayers.get(renderType);

                if(uploadBuffer != null) {
                    drawBuffers.upload(section, uploadBuffer, renderType);
                } else {
                    section.getDrawParameters(renderType).reset(renderArea, renderType);
                }
            }

            compileResult.updateSection();

            // [DELTA] (2026-10-29) F3/F4: la TABLA es el ESPEJO de lo que se dibuja. Se escribe AQUI,
            // al aplicar la compilacion y con los valores ya finales (incluidos los 0/-1 de los tipos
            // que no subieron nada, que es como se "borra" un registro). El objeto DrawParameters
            // sigue siendo el dueno del ARENA y es el que libera segmentos en reset(). (o_o)
            // PENDIENTE F4: si un slot se reutiliza por otra seccion antes de que esta compile, el
            // registro es del anterior; el cull necesita la marca de generacion para no dibujarlo. (u_u)
            for(TerrainRenderType renderType : TerrainRenderType.VALUES) {
                section.publishDrawParameters(renderType);
            }

            // [DELTA] (2026-10-29) Paso 6 (H3): la geometria acaba de quedar visible. Es la latencia
            // que siente el jugador, de punta a punta (sucia -> aplicada). (μ_μ)
            if (compileResult.dirtySinceNanos != 0L) {
                ChunkBuildStats.recordRebuildLatency(
                        System.nanoTime() - compileResult.dirtySinceNanos, compileResult.fromPlayer);
            }

            // [DELTA] (2026-10-29) Y la de TUBERIA (encolada -> aplicada), que es la que dice si hay
            // atasco de verdad: la de arriba incluye el tiempo que la seccion no hacia falta. (o_O)
            if (compileResult.scheduledNanos != 0L) {
                ChunkBuildStats.recordPipelineLatency(System.nanoTime() - compileResult.scheduledNanos);
            }

            if (firstBuild && Initializer.CONFIG.chunkFadeIn)
                section.markFadeStart(System.nanoTime());

            // geometry reached the GPU; bump so shadow consumers refresh (translucent-only re-sorts don't)
            WorldRenderer.bumpGeometryVersion();
        }
        else {
            UploadBuffer uploadBuffer = compileResult.renderedLayers.get(TerrainRenderType.TRANSLUCENT);
            drawBuffers.upload(section, uploadBuffer, TerrainRenderType.TRANSLUCENT);
        }
        return true;
    }

    /**
     * true si cabe mas trabajo de meshing (con carriles). Se consulta ANTES de
     * {@code createCompileTask}, que es donde se paga la region.
     */
    public boolean canSchedule() {
        VkBuildLanes lanes = this.lanes;
        return lanes == null || lanes.canAccept();
    }

    public boolean isIdle() {
        VkBuildLanes lanes = this.lanes;
        boolean colasVacias = this.compileResults.isEmpty() && this.playerResults.isEmpty();

        if (lanes != null) {
            return lanes.isIdle() && colasVacias;
        }

        return this.threads != null && this.idleThreads == this.threads.length && colasVacias;
    }

    public void clearBatchQueue() {
        while(!this.highPriorityTasks.isEmpty()) {
            ChunkTask chunkTask = this.highPriorityTasks.poll();
            if (chunkTask != null) {
                chunkTask.discard();
            }
        }

        while(!this.lowPriorityTasks.isEmpty()) {
            ChunkTask chunkTask = this.lowPriorityTasks.poll();
            if (chunkTask != null) {
                chunkTask.discard();
            }
        }

        CompileResult compileResult;
        while ((compileResult = this.compileResults.poll()) != null) {
            compileResult.releaseBuffers();
        }

        while ((compileResult = this.playerResults.poll()) != null) {
            compileResult.releaseBuffers();
        }
    }

    public String getStats() {
        VkBuildLanes lanes = this.lanes;
        int subidas = this.compileResults.size() + this.playerResults.size();

        if (lanes != null) {
            return String.format("iT: %d Ts: %d uQ: %d (lanes)", lanes.workers(), lanes.inFlight(), subidas);
        }

        int taskCount = highPriorityTasks.size() + lowPriorityTasks.size();
        return String.format("iT: %d Ts: %d uQ: %d", this.idleThreads, taskCount, subidas);
    }

    public BuilderResources[] getResourcesArray() {
        VkBuildLanes lanes = this.lanes;

        if (lanes != null) {
            return lanes.resourcesSnapshot();
        }

        return resources;
    }
}
