// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.chunk.shader;

import com.mojang.blaze3d.platform.GlStateManager;
import team.visceral.organellium.render.gl.shader.uniform.GlUniform;
import team.visceral.organellium.render.gl.shader.uniform.GlUniformFloat;
import team.visceral.organellium.render.gl.shader.uniform.GlUniformFloat3v;
import team.visceral.organellium.render.gl.shader.uniform.GlUniformFloat4v;
import team.visceral.organellium.render.gl.shader.uniform.GlUniformInt;
import team.visceral.organellium.render.gl.shader.uniform.GlUniformMatrix4f;
import team.visceral.organellium.common.util.TextureUtil;
import org.joml.Matrix4fc;
import org.lwjgl.opengl.GL32C;

import java.util.EnumMap;
import java.util.Map;
import java.util.function.IntFunction;

/**
 * A forward-rendering shader program for chunks.
 */
public class ChunkShaderInterface {
    /** Trazabilidad Q-1 (leccion 23-flags): probar que la variante se compilo. */
    private static final java.util.concurrent.atomic.AtomicBoolean ORG_SUN_LOGGED =
            new java.util.concurrent.atomic.AtomicBoolean();

    private final Map<ChunkShaderTextureSlot, GlUniformInt> uniformTextures;

    private final GlUniformMatrix4f uniformModelViewMatrix;
    private final GlUniformMatrix4f uniformProjectionMatrix;
    private final GlUniformFloat3v uniformRegionOffset;
    private final GlUniformFloat3v uniformCameraFrac;

    // Q-1: termino direccional del sol (no-op si el define esta ausente).
    private final GlUniformFloat3v uniformSunDirView;
    private final GlUniformFloat3v uniformSunColor;
    private final GlUniformFloat uniformSunStrength;
    // [DELTA] L4 (2026-10-19): luz DINAMICA render-only. xyz = posicion de la fuente en ESPACIO DE
    // VISTA (relativa a la camara), w = intensidad 0..1. Un solo vec4 (K=1: la fuente en la mano);
    // extensible a array sin cambiar el contrato. Con w=0 el termino es INERTE => vanilla exacto.
    private final GlUniformFloat4v uniformDynLight;
    private final GlUniformFloat uniformDynLightRadius;
    // [DELTA] L2 (2026-10-19): color del emisor, promediado de SU textura (EmitterColor). Modula la
    // luz; el brillo lo fija la intensidad. (1,1,1) = sin tinte = como L4.
    private final GlUniformFloat3v uniformDynLightColor;
    // Q-1b: termino lunar (la direccion se reutiliza -u_SunDirView en el shader).
    private final GlUniformFloat3v uniformMoonColor;
    private final GlUniformFloat uniformMoonStrength;

    // The fog shader component used by this program in order to setup the appropriate GL state
    private final ChunkShaderFogComponent fogShader;

    public ChunkShaderInterface(ShaderBindingContext context, ChunkShaderOptions options) {
        this.uniformModelViewMatrix = bindUniformOptional(context, "u_ModelViewMatrix", GlUniformMatrix4f::new);
        this.uniformProjectionMatrix = bindUniformOptional(context, "u_ProjectionMatrix", GlUniformMatrix4f::new);
        this.uniformRegionOffset = bindUniformOptional(context, "u_RegionOffset", GlUniformFloat3v::new);
        this.uniformCameraFrac = bindUniformOptional(context, "u_CameraFrac", GlUniformFloat3v::new);
        this.uniformSunDirView = bindUniformOptional(context, "u_SunDirView", GlUniformFloat3v::new);
        this.uniformSunColor = bindUniformOptional(context, "u_SunColor", GlUniformFloat3v::new);
        this.uniformSunStrength = bindUniformOptional(context, "u_SunStrength", GlUniformFloat::new);
        // [DELTA] L4 (2026-10-19): luz dinamica. `bindUniformOptional` => si el shader no declara los
        // uniformes (variante sin ellos) queda null y el setter es no-op: cero costo.
        this.uniformDynLight = bindUniformOptional(context, "u_DynLight", GlUniformFloat4v::new);
        this.uniformDynLightRadius = bindUniformOptional(context, "u_DynLightRadius", GlUniformFloat::new);
        this.uniformDynLightColor = bindUniformOptional(context, "u_DynLightColor", GlUniformFloat3v::new);
        this.uniformMoonColor = bindUniformOptional(context, "u_MoonColor", GlUniformFloat3v::new);
        this.uniformMoonStrength = bindUniformOptional(context, "u_MoonStrength", GlUniformFloat::new);

        // Trazabilidad Q-1 (leccion 23-flags): sin esta linea, "el flag nunca llego"
        // y "el termino no se nota" son indistinguibles. Si el GLSL hubiera fallado,
        // el programa ni linkea -> esta linea NO aparece.
        if (options.sunDirectional() && ORG_SUN_LOGGED.compareAndSet(false, true)) {
            org.apache.logging.log4j.LogManager.getLogger("Organellium/Render")
                    .info("[Q1Sun] variante USE_SUN_DIRECTIONAL compilada "
                            + "(flag organellium.render.sunDirectional=true)");
        }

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

    /**
     * Q-1: termino direccional del sol. La direccion va en ESPACIO DE VISTA (la
     * normal de la cara tambien se deriva en vista via dFdx/dFdy); no-op cuando
     * los uniformes no existen (flag OFF = variante sin define).
     */
    public void setSunData(float dirX, float dirY, float dirZ,
            float colorR, float colorG, float colorB, float strength) {
        if (this.uniformSunDirView != null && this.uniformSunDirView.getLocation() >= 0) {
            this.uniformSunDirView.set(dirX, dirY, dirZ);
        }
        if (this.uniformSunColor != null && this.uniformSunColor.getLocation() >= 0) {
            this.uniformSunColor.set(colorR, colorG, colorB);
        }
        if (this.uniformSunStrength != null && this.uniformSunStrength.getLocation() >= 0) {
            this.uniformSunStrength.setFloat(strength);
        }
    }

    /**
     * [DELTA] L4 (2026-10-19): luz DINAMICA render-only. `posView` va en ESPACIO DE VISTA relativa a
     * la camara (el shader la compara contra `v_FragViewPos`, que tambien esta en vista). `intensity`
     * 0..1: con 0 el termino es INERTE => el look es exactamente vanilla.
     */
    public void setDynamicLight(float posViewX, float posViewY, float posViewZ,
            float intensity, float radius, float colorR, float colorG, float colorB) {
        if (this.uniformDynLight != null && this.uniformDynLight.getLocation() >= 0) {
            ORG_DYN_LIGHT_TMP[0] = posViewX;
            ORG_DYN_LIGHT_TMP[1] = posViewY;
            ORG_DYN_LIGHT_TMP[2] = posViewZ;
            ORG_DYN_LIGHT_TMP[3] = intensity;
            this.uniformDynLight.set(ORG_DYN_LIGHT_TMP);
        }
        if (this.uniformDynLightRadius != null && this.uniformDynLightRadius.getLocation() >= 0) {
            this.uniformDynLightRadius.setFloat(radius);
        }
        if (this.uniformDynLightColor != null && this.uniformDynLightColor.getLocation() >= 0) {
            this.uniformDynLightColor.set(colorR, colorG, colorB);
        }
    }

    /** Buffer reusado: la luz dinamica se sube por frame y no queremos basura por frame. */
    private static final float[] ORG_DYN_LIGHT_TMP = new float[4];

    /**
     * Q-1b: termino lunar. La direccion NO tiene uniform propio: la luna es
     * opuesta al sol por identidad geometrica -> el shader usa -u_SunDirView.
     */
    public void setMoonData(float colorR, float colorG, float colorB, float strength) {
        if (this.uniformMoonColor != null && this.uniformMoonColor.getLocation() >= 0) {
            this.uniformMoonColor.set(colorR, colorG, colorB);
        }
        if (this.uniformMoonStrength != null && this.uniformMoonStrength.getLocation() >= 0) {
            this.uniformMoonStrength.setFloat(strength);
        }
    }
}
