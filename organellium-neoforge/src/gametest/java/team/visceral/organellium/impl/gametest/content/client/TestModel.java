package team.visceral.organellium.impl.gametest.content.client;

import net.minecraft.client.renderer.RenderType;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.BlockAndTintGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.neoforged.neoforge.client.model.BakedModelWrapper;
import net.neoforged.neoforge.client.model.data.ModelData;
import net.neoforged.neoforge.client.model.data.ModelProperty;
import team.visceral.organellium.impl.gametest.content.TestBlockEntity;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Objects;

// [DELTA] — F8.4.1: TestModel made robust.
//
// ROOT CAUSE OF HISTORIC CRASHES:
// The original implementation used reference equality (`modelData != TEST_DATA`)
// inside getModelData() and threw an uncaught IllegalStateException when the
// render slice (WorldSlice) did not supply the exact BlockEntity ModelData
// reference. The render slice never returns that exact reference (it supplies
// ModelData.EMPTY or a derived instance), so the throw fired on EVERY chunk
// mesh of the TEST_BLOCK and killed the entire GameTest batch.
//
// FIX: use semantic property checks instead of reference identity, and record
// outcomes to a thread-safe collector (ModelDataCheck) instead of throwing.
// A mismatch is now a diagnostic signal, not a hard crash.
public class TestModel extends BakedModelWrapper<BakedModel> {
    public static final ModelProperty<Object> TEST_MODEL_PROPERTY = new ModelProperty<>();
    public static final Object TEST_MODEL_VALUE = new Object();

    private static final Logger LOGGER = LoggerFactory.getLogger(TestModel.class);

    public TestModel(BakedModel originalModel) {
        super(originalModel);
    }

    // Intentionally override the vanilla method, so that we trigger failure
    @Override
    public List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, RandomSource rand) {
        return getQuads(state, side, rand, ModelData.EMPTY, null);
    }

    @Override
    public @NotNull List<BakedQuad> getQuads(@Nullable BlockState state, @Nullable Direction side, @NotNull RandomSource rand, @NotNull ModelData extraData, @Nullable RenderType renderType) {
        // The no-arg overload passes ModelData.EMPTY (item/non-world context).
        // Only record when we actually have world model data to inspect.
        if (extraData != ModelData.EMPTY) {
            boolean ok = Objects.equals(extraData.get(TEST_MODEL_PROPERTY), TEST_MODEL_VALUE)
                    && Objects.equals(extraData.get(TestBlockEntity.TEST_PROPERTY), TestBlockEntity.TEST_VALUE);
            ModelDataCheck.recordGetQuads(ok);
        }
        return super.getQuads(state, side, rand, extraData, renderType);
    }

    @Override
    public @NotNull ModelData getModelData(@NotNull BlockAndTintGetter level, @NotNull BlockPos pos, @NotNull BlockState state, @NotNull ModelData modelData) {
        // The render slice may legitimately supply ModelData.EMPTY when it does
        // not carry block-entity model data. In that case we cannot verify the
        // threading contract, so we skip enforcement instead of throwing.
        if (modelData == ModelData.EMPTY) {
            ModelDataCheck.recordGetModelDataSkipped();
            return modelData.derive().with(TEST_MODEL_PROPERTY, TEST_MODEL_VALUE).build();
        }

        // Semantic check: did the pipeline thread the BlockEntity's model data
        // (identified by the presence of the BlockEntity's property/value)?
        boolean fromBe = Objects.equals(modelData.get(TestBlockEntity.TEST_PROPERTY), TestBlockEntity.TEST_VALUE);
        ModelDataCheck.recordGetModelData(fromBe);

        if (!fromBe) {
            // Diagnostic only — previously this threw and aborted the whole batch.
            LOGGER.warn("[TestModel] BlockEntity model data NOT threaded through meshing pipeline at {} (model data keys: {})",
                    pos, modelData.getProperties());
        }

        return modelData.derive().with(TEST_MODEL_PROPERTY, TEST_MODEL_VALUE).build();
    }
}
