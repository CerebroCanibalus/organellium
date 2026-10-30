// [DELTA] Organellium (2026-10-22): early-out defensivo: si el estado no es DYNAMIC no se reordena
// (un STATIC reordenado con needsSorting pisaria su orden bueno con indices secuenciales). (o_O)
package net.vulkanmod.render.chunk.build.task;

import net.minecraft.world.phys.Vec3;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.WorldRenderer;
import net.vulkanmod.render.chunk.build.UploadBuffer;
import net.vulkanmod.render.chunk.build.thread.BuilderResources;
import net.vulkanmod.render.chunk.build.thread.ThreadBuilderPack;
import net.vulkanmod.render.vertex.QuadSorter;
import net.vulkanmod.render.vertex.TerrainBufferBuilder;
import net.vulkanmod.render.vertex.TerrainRenderType;

public class SortTransparencyTask extends ChunkTask {

    /**
     * [DELTA] (2026-10-29) G3: contabilidad del camino de CPU que la GPU viene a sustituir. Sin estos
     * dos numeros, "el sort ya no cuesta CPU" es una afirmacion: con ellos se ve pasar de N tareas y X
     * ms a 0 en la MISMA escena. Son dos atomicos por tarea (una tarea es trabajo de fondo, no un
     * frame), asi que no necesitan bandera. (o_o)
     */
    private static final java.util.concurrent.atomic.AtomicLong CPU_TASKS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong CPU_NANOS =
            new java.util.concurrent.atomic.AtomicLong();

    public static long cpuTasks() {
        return CPU_TASKS.get();
    }

    public static double cpuMillis() {
        return CPU_NANOS.get() / 1_000_000.0d;
    }

    public SortTransparencyTask(RenderSection renderSection) {
        super(renderSection);
    }

    public String name() {
        return "rend_chk_sort";
    }

    public Result runTask(BuilderResources context) {
        final long started = System.nanoTime();

        try {
            return runSort(context);
        } finally {
            CPU_TASKS.incrementAndGet();
            CPU_NANOS.addAndGet(System.nanoTime() - started);
        }
    }

    private Result runSort(BuilderResources context) {
        ThreadBuilderPack builderPack = context.builderPack;

        if (this.cancelled.get()) {
            return Result.CANCELLED;
        }

        Vec3 vec3 = WorldRenderer.getCameraPos();
        float x = (float) vec3.x;
        float y = (float) vec3.y;
        float z = (float) vec3.z;

        CompiledSection compiledSection = this.section.getCompiledSection();
        QuadSorter.SortState transparencyState = compiledSection.transparencyState;

        // [DELTA] (2026-10-22) defensivo: si el estado no es DYNAMIC se sale SIN tocar nada. Si un
        // STATIC llegara hasta aca, storeRenderedBuffer emitiria indices SECUENCIALES y PISARIA el
        // orden bueno escrito en el mallado (el bug que el diseno evita en RenderSection). (o_O)
        if (transparencyState == null || !transparencyState.requiresDynamicSorting()) {
            return Result.SUCCESSFUL;
        }

        TerrainBufferBuilder bufferBuilder = builderPack.builder(TerrainRenderType.TRANSLUCENT);
        bufferBuilder.begin();
        bufferBuilder.restoreSortState(transparencyState);

        bufferBuilder.setupQuadSorting(x - (float) this.section.xOffset(), y - (float) this.section.yOffset(), z - (float) this.section.zOffset());
        TerrainBufferBuilder.RenderedBuffer renderedBuffer = bufferBuilder.end();

        CompileResult compileResult = new CompileResult(this.section, false);
        UploadBuffer uploadBuffer = new UploadBuffer(renderedBuffer);
        compileResult.renderedLayers.put(TerrainRenderType.TRANSLUCENT, uploadBuffer);
        renderedBuffer.release();

        if (this.cancelled.get()) {
            uploadBuffer.release();
            return Result.CANCELLED;
        }
        taskDispatcher.scheduleSectionUpdate(compileResult);
        return Result.SUCCESSFUL;
    }
}
