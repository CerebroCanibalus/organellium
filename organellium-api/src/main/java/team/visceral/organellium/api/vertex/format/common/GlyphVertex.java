// [DELTA] Organellium (2026-08-28) - Module: api
package team.visceral.organellium.api.vertex.format.common;

import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import team.visceral.organellium.api.vertex.attributes.common.ColorAttribute;
import team.visceral.organellium.api.vertex.attributes.common.LightAttribute;
import team.visceral.organellium.api.vertex.attributes.common.PositionAttribute;
import team.visceral.organellium.api.vertex.format.VertexFormatDescription;
import team.visceral.organellium.api.vertex.format.VertexFormatRegistry;
import team.visceral.organellium.api.vertex.attributes.common.TextureAttribute;

public final class GlyphVertex  {
    public static final VertexFormatDescription FORMAT = VertexFormatRegistry.instance()
            .get(DefaultVertexFormat.POSITION_COLOR_TEX_LIGHTMAP);

    public static final int STRIDE = 28;

    private static final int OFFSET_POSITION = 0;
    private static final int OFFSET_COLOR = 12;
    private static final int OFFSET_TEXTURE = 16;
    private static final int OFFSET_LIGHT = 24;

    public static void put(long ptr, float x, float y, float z, int color, float u, float v, int light) {
        PositionAttribute.put(ptr + OFFSET_POSITION, x, y, z);
        ColorAttribute.set(ptr + OFFSET_COLOR, color);
        TextureAttribute.put(ptr + OFFSET_TEXTURE, u, v);
        LightAttribute.set(ptr + OFFSET_LIGHT, light);
    }
}
