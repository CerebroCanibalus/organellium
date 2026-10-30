// [DELTA] Organellium (2026-10-22): requiresDynamicSorting() = el estado no es nulo y su nivel es
// DYNAMIC (lo lee RenderSection.resortTransparency). (^-^)
package net.vulkanmod.render.chunk.build.task;

import com.google.common.collect.Lists;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.vulkanmod.render.vertex.QuadSorter;
import net.vulkanmod.render.vertex.TerrainBufferBuilder;

import org.jetbrains.annotations.Nullable;
import java.util.List;

public class CompiledSection {
    public static final CompiledSection UNCOMPILED = new CompiledSection();

    // [DELTA] (2026-10-29) publico: lo lee RenderSection para publicar FLAG_HAS_GEOMETRY en la tabla. (o_o)
    public boolean isCompletelyEmpty = false;
    final List<BlockEntity> blockEntities = Lists.newArrayList();
    @Nullable QuadSorter.SortState transparencyState;

    public boolean hasTransparencyState() {
        return this.transparencyState != null;
    }

    /**
     * [DELTA] (2026-10-22) true SOLO si el orden cambia con la camara (nivel DYNAMIC). Las NONE (un
     * solo plano: un vaso de agua, un panel de cristal) no necesitan orden y las STATIC ya se
     * ordenaron en el mallado => esas no deben gastar un slot de los 15 por frame. (o_O)
     */
    public boolean requiresDynamicSorting() {
        return this.transparencyState != null && this.transparencyState.requiresDynamicSorting();
    }

    /**
     * [DELTA] (2026-10-29) G3: el estado de orden tal cual, para que el sort de GPU se pueda verificar
     * contra el plan que produce la CPU. Devuelve null si la seccion no tiene translucido ordenable.
     * (o_o)
     */
    @Nullable
    public QuadSorter.SortState sortState() {
        return this.transparencyState;
    }

    public List<BlockEntity> getBlockEntities() {
        return this.blockEntities;
    }
}


