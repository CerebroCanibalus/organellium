// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.shader;

import team.visceral.organellium.impl.gl.shader.ShaderConstants;
import team.visceral.organellium.impl.render.ShaderModBridge;
import team.visceral.organellium.impl.render.chunk.terrain.TerrainRenderPass;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkMeshFormats;
import team.visceral.organellium.impl.render.chunk.vertex.format.ChunkVertexType;

public record ChunkShaderOptions(ChunkFogMode fog, TerrainRenderPass pass, ChunkVertexType vertexType, boolean indirectDraw, boolean lightDebug, boolean sunDirectional) {
    public ChunkShaderOptions(ChunkFogMode fog, TerrainRenderPass pass, ChunkVertexType vertexType) {
        this(fog, pass, vertexType, false, false, false);
    }

    public ChunkShaderOptions(ChunkFogMode fog, TerrainRenderPass pass, ChunkVertexType vertexType, boolean indirectDraw) {
        this(fog, pass, vertexType, indirectDraw, false, false);
    }

    public ShaderConstants constants() {
        ShaderConstants.Builder constants = ShaderConstants.builder();
        constants.addAll(this.fog.getDefines());

        if (this.pass.supportsFragmentDiscard()) {
            constants.add("USE_FRAGMENT_DISCARD");
        }

        // Embeddium: indicate whether compact vertex format is disabled to shaders
        if(this.vertexType != ChunkMeshFormats.VANILLA_LIKE) {
            constants.add("USE_VERTEX_COMPRESSION");
        }

        if (this.indirectDraw) {
            constants.add("USE_INDIRECT_DRAW");
        }

        if (this.lightDebug) {
            constants.add("USE_LIGHTMAP_DEBUG");
        }

        // Q-1: termino direccional del sol (flag de sesion, REQUIRES_GAME_RESTART).
        if (this.sunDirectional) {
            constants.add("USE_SUN_DIRECTIONAL");
        }

        constants.add("VERT_POS_SCALE", String.valueOf(this.vertexType.getPositionScale()));
        constants.add("VERT_POS_OFFSET", String.valueOf(this.vertexType.getPositionOffset()));
        constants.add("VERT_TEX_SCALE", String.valueOf(this.vertexType.getTextureScale()));

        if(!ShaderModBridge.emulateLegacyColorBrightnessFormat()) {
            constants.add("USE_VANILLA_COLOR_FORMAT");
        }

        return constants.build();
    }
}
