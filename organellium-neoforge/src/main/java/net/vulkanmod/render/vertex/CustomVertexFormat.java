package net.vulkanmod.render.vertex;

import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;

public class CustomVertexFormat {

    public static final VertexFormatElement ELEMENT_POSITION = new VertexFormatElement(0, 0,VertexFormatElement.Type.SHORT, VertexFormatElement.Usage.POSITION, 4);
    public static final VertexFormatElement ELEMENT_COLOR = new VertexFormatElement(1, 0, VertexFormatElement.Type.UBYTE, VertexFormatElement.Usage.COLOR, 4);
    public static final VertexFormatElement ELEMENT_UV0 = new VertexFormatElement(2, 0, VertexFormatElement.Type.USHORT, VertexFormatElement.Usage.UV, 2);
    public static final VertexFormatElement ELEMENT_UV2 = new VertexFormatElement(3, 2, VertexFormatElement.Type.SHORT, VertexFormatElement.Usage.UV, 2);
    public static final VertexFormatElement ELEMENT_EXTERNAL_LOD_POSITION = new VertexFormatElement(0, 0, VertexFormatElement.Type.USHORT, VertexFormatElement.Usage.POSITION, 4);
    public static final VertexFormatElement ELEMENT_EXTERNAL_LOD_SPRITE_RECT = new VertexFormatElement(2, 0, VertexFormatElement.Type.USHORT, VertexFormatElement.Usage.UV, 4);
    public static final VertexFormatElement ELEMENT_EXTERNAL_LOD_TILE_UV = new VertexFormatElement(3, 1, VertexFormatElement.Type.USHORT, VertexFormatElement.Usage.UV, 2);

    public static final VertexFormat COMPRESSED_TERRAIN = VertexFormat.builder()
            .add("Position", ELEMENT_POSITION)
            .add("Color", ELEMENT_COLOR)
            .add("UV0", ELEMENT_UV0)
            .add("UV2", ELEMENT_UV2)
            .build();

    // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): formato de 16 B = UN atributo UINTx4 (uvec4 en el
    // shader) con el layout de `Vertice16`; kill-switch `organellium.mesher.tamiz.v16=false`. (o_-)
    public static final VertexFormatElement ELEMENT_TERRAIN16 = new VertexFormatElement(0, 0,
            VertexFormatElement.Type.UINT, VertexFormatElement.Usage.POSITION, 4);

    public static final VertexFormat COMPRESSED_TERRAIN16 = VertexFormat.builder()
            .add("Terrain16", ELEMENT_TERRAIN16)
            .build();

    /** true si el formato activo de esta sesion es el de 16 B (flag de desarrollo). (o_-) */
    public static boolean terrain16Activo() {
        return team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                "organellium.mesher.tamiz.v16", true);
    }

    public static final VertexFormat EXTERNAL_LOD = VertexFormat.builder()
            .add("Position", ELEMENT_EXTERNAL_LOD_POSITION)
            .add("Color", ELEMENT_COLOR)
            .build();

    public static final VertexFormat EXTERNAL_LOD_TEXTURED = VertexFormat.builder()
            .add("Position", ELEMENT_EXTERNAL_LOD_POSITION)
            .add("Color", ELEMENT_COLOR)
            .add("SpriteRect", ELEMENT_EXTERNAL_LOD_SPRITE_RECT)
            .add("TileUV", ELEMENT_EXTERNAL_LOD_TILE_UV)
            .build();

    public static final VertexFormat NONE = VertexFormat.builder().build();
}
