// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.data.ModelData;
import org.joml.Vector3f;
import org.joml.Vector3fc;
import team.visceral.organellium.api.render.chunk.BlockRenderContext;
import team.visceral.organellium.api.render.chunk.OrganelliumBlockAndTintGetter;
import team.visceral.organellium.impl.render.matrix_stack.CachingPoseStack;
import team.visceral.organellium.impl.render.world.WorldSliceLocalGenerator;

/**
 * Internal implementation of {@link BlockRenderContext}.
 */
public class BlockRenderContextImpl implements BlockRenderContext {
    private final OrganelliumBlockAndTintGetter world;
    private final BlockAndTintGetter localSlice;

    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    private final Vector3f origin = new Vector3f();

    private final PoseStack stack = new PoseStack();

    private BlockState state;
    private BakedModel model;

    private long seed;

    private ModelData modelData;
    private RenderType renderLayer;

    public BlockRenderContextImpl(OrganelliumBlockAndTintGetter world) {
        this.world = world;
        this.localSlice = WorldSliceLocalGenerator.generate(world);
        ((CachingPoseStack) this.stack).organellium$setCachingEnabled(true);
    }

    public void update(BlockPos pos, BlockPos origin, BlockState state, BakedModel model, long seed, ModelData modelData, RenderType renderLayer) {
        this.pos.set(pos);
        this.origin.set(origin.getX(), origin.getY(), origin.getZ());

        this.state = state;
        this.model = model;

        this.seed = seed;

        this.modelData = modelData;
        this.renderLayer = renderLayer;
    }

    @Override
    public BlockPos pos() {
        return this.pos;
    }

    @Override
    public OrganelliumBlockAndTintGetter world() {
        return this.world;
    }

    @Override
    public BlockAndTintGetter localSlice() {
        return this.localSlice;
    }

    @Override
    public BlockState state() {
        return this.state;
    }

    @Override
    public PoseStack stack() {
        return this.stack;
    }

    @Override
    public BakedModel model() {
        return this.model;
    }

    @Override
    public Vector3fc origin() {
        return this.origin;
    }

    @Override
    public long seed() {
        return this.seed;
    }

    @Override
    public ModelData modelData() {
        return this.modelData;
    }

    @Override
    public RenderType renderLayer() {
        return this.renderLayer;
    }
}
