// [DELTA] Ported from FerriteCore 9.0.0 (MIT) — BlockState cache dedup (VoxelShape dedup).
// Mejorado: usa reflection en lugar de accessors mixin.
package team.visceral.organellium.worldgen.voxeldedup.hash;

import it.unimi.dsi.fastutil.Hash;
import net.minecraft.core.Direction;
import net.minecraft.world.phys.shapes.SliceShape;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.lang.reflect.Field;

public class SliceShapeHash implements Hash.Strategy<SliceShape> {
    public static final SliceShapeHash INSTANCE = new SliceShapeHash();

    private static Field delegateF, axisF;

    static {
        try {
            delegateF = SliceShape.class.getDeclaredField("delegate");
            delegateF.setAccessible(true);
            axisF = SliceShape.class.getDeclaredField("axis");
            axisF.setAccessible(true);
        } catch (Exception e) { }
    }

    private static VoxelShape getDelegate(SliceShape s) { try { return (VoxelShape) delegateF.get(s); } catch (Exception e) { return null; } }
    private static Direction.Axis getAxis(SliceShape s) { try { return (Direction.Axis) axisF.get(s); } catch (Exception e) { return null; } }

    @Override
    public int hashCode(SliceShape o) {
        return 31 * VoxelShapeHash.INSTANCE.hashCode(getDelegate(o))
                + getAxis(o).ordinal();
    }

    @Override
    public boolean equals(SliceShape a, SliceShape b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return getAxis(a) == getAxis(b)
                && VoxelShapeHash.INSTANCE.equals(getDelegate(a), getDelegate(b));
    }
}