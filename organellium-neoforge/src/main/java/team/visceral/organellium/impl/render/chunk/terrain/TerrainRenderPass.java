// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.terrain;

import net.minecraft.client.renderer.RenderType;
import team.visceral.organellium.impl.Organellium;
import team.visceral.organellium.impl.render.chunk.terrain.material.Material;

/**
 * A terrain render pass corresponds to a draw call to render some subset of terrain geometry. Passes are generally
 * used for fixed configuration that will not change from quad to quad and allow for optimizations to be made
 * within the terrain shader code at compile time (e.g. omitting the fragment discard conditional entirely on the solid pass).
 * <p></p>
 * Geometry that shares the same terrain render pass may still be able to specify some more dynamic properties. See {@link Material}
 * for more information.
 */
public class TerrainRenderPass {
    /**
     * The RenderType that is used to set up/clear GPU pipeline state.
     */
    private final RenderType layer;

    /**
     * Whether sections on this render pass should be rendered farthest-to-nearest, rather than nearest-to-farthest.
     */
    private final boolean useReverseOrder;
    /**
     * Whether fragment alpha testing should be enabled for this render pass.
     */
    private final boolean fragmentDiscard;
    /**
     * Whether this render pass wants to opt in to translucency sorting if enabled.
     */
    private final boolean useTranslucencySorting;

    public static Builder builder() {
        return new Builder();
    }

    @Deprecated
    public TerrainRenderPass(RenderType layer, boolean useReverseOrder, boolean allowFragmentDiscard) {
        this.layer = layer;

        this.useReverseOrder = useReverseOrder;
        this.fragmentDiscard = allowFragmentDiscard;
        this.useTranslucencySorting = useReverseOrder;
    }

    private TerrainRenderPass(RenderType layer, boolean useReverseOrder, boolean fragmentDiscard, boolean useTranslucencySorting) {
        this.layer = layer;
        this.useReverseOrder = useReverseOrder;
        this.fragmentDiscard = fragmentDiscard;
        this.useTranslucencySorting = useTranslucencySorting;
    }

    public boolean isReverseOrder() {
        return this.useReverseOrder;
    }

    public boolean isSorted() {
        return this.useTranslucencySorting && Organellium.canApplyTranslucencySorting();
    }

    public void startDrawing() {
        this.layer.setupRenderState();
    }

    public void endDrawing() {
        this.layer.clearRenderState();
    }

    public boolean supportsFragmentDiscard() {
        return this.fragmentDiscard;
    }

    public static final class Builder {
        private RenderType layer;
        private boolean useReverseOrder;
        private boolean fragmentDiscard;
        private boolean useTranslucencySorting;

        private Builder() {
        }

        public Builder layer(RenderType layer) {
            this.layer = layer;
            return this;
        }

        public Builder useReverseOrder(boolean useReverseOrder) {
            this.useReverseOrder = useReverseOrder;
            return this;
        }

        public Builder fragmentDiscard(boolean fragmentDiscard) {
            this.fragmentDiscard = fragmentDiscard;
            return this;
        }

        public Builder useTranslucencySorting(boolean useTranslucencySorting) {
            this.useTranslucencySorting = useTranslucencySorting;
            return this;
        }

        public TerrainRenderPass build() {
            return new TerrainRenderPass(layer, useReverseOrder, fragmentDiscard, useTranslucencySorting);
        }
    }
}
