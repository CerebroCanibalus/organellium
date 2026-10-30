// [DELTA] Ported from FerriteCore 9.0.0 (MIT) — BlockState cache dedup (VoxelShape dedup).
// Mejorado: usa reflection en lugar de accessors mixin.
package team.visceral.organellium.worldgen.voxeldedup.hash;

import it.unimi.dsi.fastutil.Hash;
import net.minecraft.world.phys.shapes.ArrayVoxelShape;
import net.minecraft.world.phys.shapes.DiscreteVoxelShape;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.lang.reflect.Field;
import java.util.Objects;

public class ArrayVoxelShapeHash implements Hash.Strategy<ArrayVoxelShape> {
    public static final ArrayVoxelShapeHash INSTANCE = new ArrayVoxelShapeHash();

    private static Field xsF, ysF, zsF, shapeF;

    static {
        try {
            xsF = ArrayVoxelShape.class.getDeclaredField("xs");
            xsF.setAccessible(true);
            ysF = ArrayVoxelShape.class.getDeclaredField("ys");
            ysF.setAccessible(true);
            zsF = ArrayVoxelShape.class.getDeclaredField("zs");
            zsF.setAccessible(true);
            shapeF = VoxelShape.class.getDeclaredField("shape");
            shapeF.setAccessible(true);
        } catch (Exception e) { }
    }

    private static Object getX(ArrayVoxelShape s) { try { return xsF.get(s); } catch (Exception e) { return null; } }
    private static Object getY(ArrayVoxelShape s) { try { return ysF.get(s); } catch (Exception e) { return null; } }
    private static Object getZ(ArrayVoxelShape s) { try { return zsF.get(s); } catch (Exception e) { return null; } }
    private static DiscreteVoxelShape getShape(ArrayVoxelShape s) { try { return (DiscreteVoxelShape) shapeF.get(s); } catch (Exception e) { return null; } }

    @Override
    public int hashCode(ArrayVoxelShape o) {
        return 31 * Objects.hash(getX(o), getY(o), getZ(o))
                + DiscreteVSHash.INSTANCE.hashCode(getShape(o));
    }

    @Override
    public boolean equals(ArrayVoxelShape a, ArrayVoxelShape b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return Objects.equals(getX(a), getX(b)) &&
                Objects.equals(getY(a), getY(b)) &&
                Objects.equals(getZ(a), getZ(b)) &&
                DiscreteVSHash.INSTANCE.equals(getShape(a), getShape(b));
    }
}