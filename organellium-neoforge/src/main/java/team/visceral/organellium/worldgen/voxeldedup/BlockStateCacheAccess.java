// [DELTA] Ported from FerriteCore 9.0.0 (MIT) — BlockState cache dedup (VoxelShape dedup).
package team.visceral.organellium.worldgen.voxeldedup;

import net.minecraft.world.phys.shapes.VoxelShape;
import org.jetbrains.annotations.Nullable;

public interface BlockStateCacheAccess {
    VoxelShape getCollisionShape();

    void setCollisionShape(VoxelShape newShape);

    boolean[] getFaceSturdy();

    void setFaceSturdy(boolean[] newFaceSturdyArray);
}