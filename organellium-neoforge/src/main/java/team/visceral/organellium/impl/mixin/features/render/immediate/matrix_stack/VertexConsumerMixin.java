// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.render.immediate.matrix_stack;

import com.mojang.blaze3d.vertex.PoseStack;
import com.mojang.blaze3d.vertex.VertexConsumer;
import team.visceral.organellium.common.math.MatrixHelperInternal;
import org.joml.Math;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(VertexConsumer.class)
public interface VertexConsumerMixin {
    @Shadow
    VertexConsumer setNormal(float x, float y, float z);

    @Shadow
    VertexConsumer addVertex(float x, float y, float z);

    /**
     * @reason Avoid allocations
     * @author JellySquid
     */
    @Overwrite
    default VertexConsumer addVertex(Matrix4f matrix, float x, float y, float z) {
        float xt = MatrixHelperInternal.transformPositionX(matrix, x, y, z);
        float yt = MatrixHelperInternal.transformPositionY(matrix, x, y, z);
        float zt = MatrixHelperInternal.transformPositionZ(matrix, x, y, z);

        return this.addVertex(xt, yt, zt);
    }

    /**
     * @reason Avoid allocations
     * @author JellySquid
     */
    @Overwrite
    default VertexConsumer setNormal(PoseStack.Pose pose, float x, float y, float z) {
        final Matrix3f matrix = pose.normal();
        float xt = MatrixHelperInternal.transformNormalX(matrix, x, y, z);
        float yt = MatrixHelperInternal.transformNormalY(matrix, x, y, z);
        float zt = MatrixHelperInternal.transformNormalZ(matrix, x, y, z);

        if (!pose.trustedNormals) {
            float scalar = Math.invsqrt(Math.fma(xt, xt, Math.fma(yt, yt, zt * zt)));

            xt *= scalar;
            yt *= scalar;
            zt *= scalar;
        }

        return this.setNormal(xt, yt, zt);
    }
}
