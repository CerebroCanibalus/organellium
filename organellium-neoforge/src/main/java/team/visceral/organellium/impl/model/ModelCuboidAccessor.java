package team.visceral.organellium.impl.model;

import team.visceral.organellium.impl.render.immediate.model.ModelCuboid;
import org.jetbrains.annotations.Nullable;

public interface ModelCuboidAccessor {
    ModelCuboid sodium$copy();

    @Nullable
    ModelCuboid organellium$getSimpleCuboid();
}
