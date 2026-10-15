// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.model.quad;

import team.visceral.organellium.render.model.quad.properties.ModelQuadFacing;
import team.visceral.organellium.render.chunk.sprite.SpriteTransparencyLevel;
import org.jetbrains.annotations.Nullable;

public interface BakedQuadView extends ModelQuadView {
    ModelQuadFacing getNormalFace();
    
    boolean hasShade();

    void setFlags(int flags);

    @Nullable SpriteTransparencyLevel getTransparencyLevel();
}
