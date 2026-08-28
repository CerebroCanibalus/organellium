// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.render.chunk.shader;

import com.mojang.blaze3d.platform.GlStateManager;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniform;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniformFloat3v;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniformInt;
import team.visceral.organellium.impl.gl.shader.uniform.GlUniformMatrix4f;
import team.visceral.organellium.impl.util.TextureUtil;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL32C;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * A forward-rendering shader program for chunks.
 */
public class ChunkShaderInterface {
    private final Map<ChunkShaderTextureSlot, GlUniformInt> uniformTextures;

    private final GlUniformMatrix4f uniformModelViewMatrix;
    private final GlUniformMatrix4f uniformProjectionMatrix;
    private final GlUniformFloat3v uniformRegionOffset;
    private final GlUniformFloat3v uniformCameraFrac;

    // The fog shader component used by this program in order to setup the appropriate GL state
    private final ChunkShaderFogComponent fogShader;

    public ChunkShaderInterface(ShaderBindingContext context, ChunkShaderOptions options) {
        this.uniformModelViewMatrix = bindUniformOptional(context, "u_ModelViewMatrix", GlUniformMatrix4f::new);
        this.uniformProjectionMatrix = bindUniformOptional(context, "u_ProjectionMatrix", GlUniformMatrix4f::new);
        this.uniformRegionOffset = bindUniformOptional(context, "u_RegionOffset", GlUniformFloat3v::new);
        this.uniformCameraFrac = bindUniformOptional(context, "u_CameraFrac", GlUniformFloat3v::new);

        this.uniformTextures = new EnumMap<>(ChunkShaderTextureSlot.class);
        this.uniformTextures.put(ChunkShaderTextureSlot.BLOCK, bindUniformOptional(context, "u_BlockTex", GlUniformInt::new));
        this.uniformTextures.put(ChunkShaderTextureSlot.LIGHT, bindUniformOptional(context, "u_LightTex", GlUniformInt::new));

        this.fogShader = options.fog().getFactory().apply(context);
    }

    public void setupState() {
        this.bindTexture(ChunkShaderTextureSlot.BLOCK, TextureUtil.getBlockTextureId());
        this.bindTexture(ChunkShaderTextureSlot.LIGHT, TextureUtil.getLightTextureId());

        this.fogShader.setup();
    }

    private void bindTexture(ChunkShaderTextureSlot slot, int textureId) {
        int unit = slot.getTextureUnit();
        GlStateManager._activeTexture(GL32C.GL_TEXTURE0 + unit);
        GlStateManager._bindTexture(textureId);

        var uniform = this.uniformTextures.get(slot);
        uniform.setInt(unit);
    }

    static <U extends GlUniform<?>> U bindUniformOptional(ShaderBindingContext context, String name, IntFunction<U> factory) {
        int index = org.lwjgl.opengl.GL20C.glGetUniformLocation(context.getProgramHandle(), name);
        if (index < 0) {
            // Uniform was optimized out by the shader compiler; return a no-op uniform.
            return factory.apply(-1);
        }
        return factory.apply(index);
    }

    public void setProjectionMatrix(Matrix4fc matrix) {
        if (this.uniformProjectionMatrix != null && this.uniformProjectionMatrix.getLocation() >= 0) {
            this.uniformProjectionMatrix.set(matrix);
        }
    }

    public void setModelViewMatrix(Matrix4fc matrix) {
        if (this.uniformModelViewMatrix != null && this.uniformModelViewMatrix.getLocation() >= 0) {
            this.uniformModelViewMatrix.set(matrix);
        }
    }

    public void setRegionOffset(float x, float y, float z) {
        if (this.uniformRegionOffset != null && this.uniformRegionOffset.getLocation() >= 0) {
            this.uniformRegionOffset.set(x, y, z);
        }
    }

    public void setCameraFrac(float x, float y, float z) {
        if (this.uniformCameraFrac != null && this.uniformCameraFrac.getLocation() >= 0) {
            this.uniformCameraFrac.set(x, y, z);
        }
    }
}
