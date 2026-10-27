// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.vertex.format.common;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import team.visceral.organellium.api.math.MatrixHelper;
import team.visceral.organellium.api.vertex.attributes.common.ColorAttribute;
import team.visceral.organellium.api.vertex.attributes.common.PositionAttribute;
import team.visceral.organellium.api.vertex.format.VertexFormatDescription;
import team.visceral.organellium.api.vertex.format.VertexFormatRegistry;
import org.joml.Matrix4f;

public final class ColorVertex {
    public static final VertexFormatDescription FORMAT = VertexFormatRegistry.instance()
            .get(DefaultVertexFormat.POSITION_COLOR);

    public static final int STRIDE = 16;

    private static final int OFFSET_POSITION = 0;
    private static final int OFFSET_COLOR = 12;

    public static void put(long ptr, Matrix4f matrix, float x, float y, float z, int color) {
        float xt = MatrixHelper.transformPositionX(matrix, x, y, z);
        float yt = MatrixHelper.transformPositionY(matrix, x, y, z);
        float zt = MatrixHelper.transformPositionZ(matrix, x, y, z);

        put(ptr, xt, yt, zt, color);
    }

    public static void put(long ptr, float x, float y, float z, int color) {
        PositionAttribute.put(ptr + OFFSET_POSITION, x, y, z);
        ColorAttribute.set(ptr + OFFSET_COLOR, color);
    }
}
