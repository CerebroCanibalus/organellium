// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.mixin.features.model;

import team.visceral.organellium.impl.Organellium;
import net.minecraft.client.renderer.block.model.BlockElement;
import team.visceral.organellium.render.model.EpsilonizableBlockElement;
import team.visceral.organellium.impl.util.PlatformUtil;
import org.joml.Vector3f;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(BlockElement.class)
public class BlockElementMixin implements EpsilonizableBlockElement {
    @Shadow
    @Final
    public Vector3f from;
    @Shadow
    @Final
    public Vector3f to;

    private boolean organellium$hasEpsilonized;

    @Override
    public synchronized void organellium$epsilonize() {
        if(!organellium$hasEpsilonized) {
            organellium$hasEpsilonized = true;
            if (!PlatformUtil.isLoadValid() || !Organellium.options().performance.useCompactVertexFormat) {
                return;
            }
            organellium$epsilonize(from);
            organellium$epsilonize(to);
        }
    }

    private static void organellium$epsilonize(Vector3f v) {
        v.x = organellium$epsilonize(v.x);
        v.y = organellium$epsilonize(v.y);
        v.z = organellium$epsilonize(v.z);
    }

    private static final float organellium$MINIMUM_EPSILON = 0.008f;

    private static float organellium$epsilonize(float f) {
        int roundedCoord = Math.round(f);
        float difference = f - roundedCoord;
        // Ignore components that are integers or far enough away from a texel for epsilonizing to be unnecessary
        if(difference == 0 || Math.abs(difference) >= organellium$MINIMUM_EPSILON) {
            return f;
        } else {
            // "Push" the coordinate slightly further away from the texel so z-fighting is less likely
            // This maps e.g. 0.001 -> 0.01, which should be enough
            return roundedCoord + (difference * 10);
        }
    }
}
