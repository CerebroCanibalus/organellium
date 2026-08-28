// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.vertex.format.common;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import team.visceral.organellium.api.vertex.attributes.common.ColorAttribute;
import team.visceral.organellium.api.vertex.attributes.common.NormalAttribute;
import team.visceral.organellium.api.vertex.attributes.common.PositionAttribute;
import team.visceral.organellium.api.vertex.format.VertexFormatDescription;
import team.visceral.organellium.api.vertex.format.VertexFormatRegistry;

public final class LineVertex  {
    public static final VertexFormatDescription FORMAT = VertexFormatRegistry.instance()
            .get(DefaultVertexFormat.POSITION_COLOR_NORMAL);

    public static final int STRIDE = 20;

    private static final int OFFSET_POSITION = 0;
    private static final int OFFSET_COLOR = 12;
    private static final int OFFSET_NORMAL = 16;

    public static void put(long ptr,
                           float x, float y, float z, int color, int normal) {
        PositionAttribute.put(ptr + OFFSET_POSITION, x, y, z);
        ColorAttribute.set(ptr + OFFSET_COLOR, color);
        NormalAttribute.set(ptr + OFFSET_NORMAL, normal);
    }
}
