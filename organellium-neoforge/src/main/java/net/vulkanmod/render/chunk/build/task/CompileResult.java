package net.vulkanmod.render.chunk.build.task;

import net.minecraft.client.renderer.chunk.VisibilitySet;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.vulkanmod.interfaces.VisibilitySetExtended;
import net.vulkanmod.render.chunk.ChunkArea;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.build.UploadBuffer;
import net.vulkanmod.render.vertex.QuadSorter;
import net.vulkanmod.render.vertex.TerrainRenderType;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;

public class CompileResult {
    public final RenderSection renderSection;
    public final boolean fullUpdate;
    public boolean hasReflective;
    private final ChunkArea chunkArea;
    private final int xOffset;
    private final int yOffset;
    private final int zOffset;

    final List<BlockEntity> globalBlockEntities = new ArrayList<>();
    final List<BlockEntity> blockEntities = new ArrayList<>();
    public final EnumMap<TerrainRenderType, UploadBuffer> renderedLayers = new EnumMap<>(TerrainRenderType.class);

    VisibilitySet visibilitySet;
    QuadSorter.SortState transparencyState;
    CompiledSection compiledSection;

    // [DELTA] (2026-10-29) Paso 6 (H3): origen de la latencia, capturado al crear la tarea. Publicos
    // porque los lee TaskDispatcher, que vive en otro paquete. (o_o)
    public long dirtySinceNanos;
    public boolean fromPlayer;
    public long scheduledNanos;

    // [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): extraccion para el mesher de GPU (null = camino
    // CPU de siempre). La llena `BuildTask` y la consume `MesherGpu`/`TaskDispatcher`. (o_-)
    public team.visceral.organellium.render.tamiz.ExtraccionMalla.Datos extraccionGpu;

    /**
     * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): fija si la seccion resultado queda vacia. El worker
     * no sabe aun cuantos quads emitira la GPU; lo sabe al aplicar el contador. (o_-)
     */
    public void marcarVacia(boolean vacia) {
        if (this.compiledSection != null) {
            this.compiledSection.isCompletelyEmpty = vacia;
        }
    }

    CompileResult(RenderSection renderSection, boolean fullUpdate) {
        this.renderSection = renderSection;
        this.fullUpdate = fullUpdate;
        this.chunkArea = renderSection.getChunkArea();
        this.xOffset = renderSection.xOffset();
        this.yOffset = renderSection.yOffset();
        this.zOffset = renderSection.zOffset();
    }

    public boolean matchesCurrentSection() {
        return this.renderSection.getChunkArea() == this.chunkArea
                && this.renderSection.xOffset() == this.xOffset
                && this.renderSection.yOffset() == this.yOffset
                && this.renderSection.zOffset() == this.zOffset;
    }

    public void releaseBuffers() {
        this.renderedLayers.values().forEach(UploadBuffer::release);
        this.renderedLayers.clear();
    }

    public void updateSection() {
        this.renderSection.updateGlobalBlockEntities(globalBlockEntities);
        // [DELTA] LUMINA PERF (2026-12-21): LA VISIBILIDAD VA ANTES QUE LA BANDERA `COMPILED`.
        // El snapshot del grafo lee el espejo plano (`graphVis`/`graphFlags`) mientras el worker
        // resuelve; con la bandera puesta antes, una lectura cruzada veria `compiled` con la
        // visibilidad VIEJA (0 tras un reset) y cerraria los vecinos un frame. En este orden, el
        // estado intermedio siempre es "sin compilar" = desconocido = abierto (CullFlags.UNKNOWN_OPEN).
        // (o_-)
        this.renderSection.setVisibility(((VisibilitySetExtended)visibilitySet).getVisibility());
        this.renderSection.setCompiledSection(compiledSection);
        this.renderSection.setCompletelyEmpty(compiledSection.isCompletelyEmpty);
        this.renderSection.setContainsBlockEntities(!blockEntities.isEmpty());
        this.renderSection.setReflective(hasReflective);
    }
}
