// [DELTA] Ported from FerriteCore 9.0.0 (MIT) — BlockState cache dedup (VoxelShape dedup).
// Mejorado: usa reflection en lugar de accessors mixin (evita dependencia de MixinPlugin).
package team.visceral.organellium.worldgen.voxeldedup.hash;

import it.unimi.dsi.fastutil.Hash;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.CubeVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.SliceShape;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.lang.reflect.Field;

public class VoxelShapeHash implements Hash.Strategy<VoxelShape> {
    public static final VoxelShapeHash INSTANCE = new VoxelShapeHash();

    private static Field shapeField;
    private static Field xsField, ysField, zsField;
    private static Field delegateField, axisField;

    static {
        try {
            shapeField = VoxelShape.class.getDeclaredField("shape");
            shapeField.setAccessible(true);
            xsField = ArrayVoxelShape.class.getDeclaredField("xs");
            xsField.setAccessible(true);
            ysField = ArrayVoxelShape.class.getDeclaredField("ys");
            ysField.setAccessible(true);
            zsField = ArrayVoxelShape.class.getDeclaredField("zs");
            zsField.setAccessible(true);
            delegateField = SliceShape.class.getDeclaredField("delegate");
            delegateField.setAccessible(true);
            axisField = SliceShape.class.getDeclaredField("axis");
            axisField.setAccessible(true);
        } catch (Exception e) {
            // ignore
        }
    }

    private static DiscreteVoxelShape getShape(VoxelShape s) {
        try { return (DiscreteVoxelShape) shapeField.get(s); } catch (Exception e) { return null; }
    }

    private static Object getArrayPoints(ArrayVoxelShape s, Field f) {
        try { return f.get(s); } catch (Exception e) { return null; }
    }

    @Override
    public int hashCode(VoxelShape o) {
        if (o instanceof SliceShape access) {
            return SliceShapeHash.INSTANCE.hashCode(access);
        } else if (o instanceof ArrayVoxelShape access) {
            return ArrayVoxelShapeHash.INSTANCE.hashCode(access);
        } else if (isCubeShape(o)) {
            return DiscreteVSHash.INSTANCE.hashCode(getShape(o));
        } else {
            return o.hashCode();
        }
    }

    @Override
    public boolean equals(VoxelShape a, VoxelShape b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a.getClass() != b.getClass()) return false;
        if (a instanceof SliceShape accessA) {
            return SliceShapeHash.INSTANCE.equals(accessA, (SliceShape) b);
        } else if (a instanceof ArrayVoxelShape accessA) {
            return ArrayVoxelShapeHash.INSTANCE.equals(accessA, (ArrayVoxelShape) b);
        } else if (isCubeShape(a)) {
            return DiscreteVSHash.INSTANCE.equals(getShape(a), getShape(b));
        } else {
            return a.equals(b);
        }
    }

    private boolean isCubeShape(Object o) {
        return o instanceof CubeVoxelShape;
    }
}