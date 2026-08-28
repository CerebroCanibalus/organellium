// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.render.chunk;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.joml.Vector3fc;

/**
 * Holds the context for the current block being rendered in a chunk section. Implementations are reused rather than
 * being freshly constructed for each block to avoid allocations.
 */
public interface BlockRenderContext {
    /**
     * @return The position (in world space) of the block being rendered
     */
    BlockPos pos();

    /**
     * @return The world which the block is being rendered from
     */
    OrganelliumBlockAndTintGetter world();

    /**
     * @return The world which the block is being rendered from. Guaranteed to be a new object for each subchunk.
     */
    BlockAndTintGetter localSlice();

    /**
     * @return The state of the block being rendered
     */
    BlockState state();

    /**
     * @return A PoseStack for custom renderers
     */
    PoseStack stack();

    /**
     * @return The model used for this block
     */
    BakedModel model();

    /**
     * @return The origin of the block within the model
     */
    Vector3fc origin();

    /**
     * @return The PRNG seed for rendering this block
     */
    long seed();

    /**
     * @return The additional data for model instance
     */
    ModelData modelData();

    /**
     * @return The render layer for model rendering
     */
    RenderType renderLayer();
}
