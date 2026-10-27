// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.common.math;

import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.core.Direction;
import org.joml.Math;
import org.joml.Matrix3f;
import org.joml.Matrix4f;
import team.visceral.organellium.common.util.NormI8Internal;

/**
 * Internal copy of {@link team.visceral.organellium.api.math.MatrixHelper} used by mixins
 * and internal classes to avoid classloader issues during mixin transformation.
 *
 * <p>The API version must not be referenced from mixin classes because the API jar
 * is not guaranteed to be loadable during mixin application. This copy is identical
 * and lives entirely within the implementation module.</p>
 */
public final class MatrixHelperInternal {
    public static int transformNormal(Matrix3f mat, float x, float y, float z) {
        float nxt = transformNormalX(mat, x, y, z);
        float nyt = transformNormalY(mat, x, y, z);
        float nzt = transformNormalZ(mat, x, y, z);
        return NormI8Internal.pack(nxt, nyt, nzt);
    }

    public static int transformNormal(Matrix3f mat, int norm) {
        float x = NormI8Internal.unpackX(norm);
        float y = NormI8Internal.unpackY(norm);
        float z = NormI8Internal.unpackZ(norm);
        return transformNormal(mat, x, y, z);
    }

    public static float transformNormalX(Matrix3f mat, float x, float y, float z) {
        return (mat.m00() * x) + ((mat.m10() * y) + (mat.m20() * z));
    }

    public static float transformNormalY(Matrix3f mat, float x, float y, float z) {
        return (mat.m01() * x) + ((mat.m11() * y) + (mat.m21() * z));
    }

    public static float transformNormalZ(Matrix3f mat, float x, float y, float z) {
        return (mat.m02() * x) + ((mat.m12() * y) + (mat.m22() * z));
    }

    public static float transformPositionX(Matrix4f mat, float x, float y, float z) {
        return (mat.m00() * x) + ((mat.m10() * y) + ((mat.m20() * z) + mat.m30()));
    }

    public static float transformPositionY(Matrix4f mat, float x, float y, float z) {
        return (mat.m01() * x) + ((mat.m11() * y) + ((mat.m21() * z) + mat.m31()));
    }

    public static float transformPositionZ(Matrix4f mat, float x, float y, float z) {
        return (mat.m02() * x) + ((mat.m12() * y) + ((mat.m22() * z) + mat.m32()));
    }

    public static void rotateZYX(PoseStack.Pose matrices, float angleZ, float angleY, float angleX) {
        matrices.pose().rotateZYX(angleZ, angleY, angleX);
        matrices.normal().rotateZYX(angleZ, angleY, angleX);
    }

    public static int transformNormal(Matrix3f matrix, boolean trustNormals, Direction direction) {
        float x, y, z;
        if (direction == Direction.DOWN) {
            x = -matrix.m10;
            y = -matrix.m11;
            z = -matrix.m12;
        } else if (direction == Direction.UP) {
            x = matrix.m10;
            y = matrix.m11;
            z = matrix.m12;
        } else if (direction == Direction.NORTH) {
            x = -matrix.m20;
            y = -matrix.m21;
            z = -matrix.m22;
        } else if (direction == Direction.SOUTH) {
            x = matrix.m20;
            y = matrix.m21;
            z = matrix.m22;
        } else if (direction == Direction.WEST) {
            x = -matrix.m00;
            y = -matrix.m01;
            z = -matrix.m02;
        } else if (direction == Direction.EAST) {
            x = matrix.m00;
            y = matrix.m01;
            z = matrix.m02;
        } else {
            throw new IllegalArgumentException("An incorrect direction enum was provided.");
        }

        if (!trustNormals) {
            float scalar = Math.invsqrt(Math.fma(x, x, Math.fma(y, y, z * z)));
            x *= scalar;
            y *= scalar;
            z *= scalar;
        }

        return NormI8Internal.pack(x, y, z);
    }

    private MatrixHelperInternal() {
    }
}
