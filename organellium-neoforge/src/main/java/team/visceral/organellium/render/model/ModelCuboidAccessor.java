// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.model;

import team.visceral.organellium.render.immediate.model.ModelCuboid;
import org.jetbrains.annotations.Nullable;

public interface ModelCuboidAccessor {
    ModelCuboid sodium$copy();

    @Nullable
    ModelCuboid organellium$getSimpleCuboid();
}
