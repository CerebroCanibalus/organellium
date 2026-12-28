// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.vulkan.shader;

import com.mojang.blaze3d.systems.RenderSystem;
import it.unimi.dsi.fastutil.objects.Object2ReferenceOpenHashMap;
import net.vulkanmod.compat.external.ExternalTerrainRenderBridge;
import net.vulkanmod.vulkan.VRenderSystem;
import net.vulkanmod.vulkan.util.MappedBuffer;

import java.util.function.Supplier;

public class Uniforms {

    public static Object2ReferenceOpenHashMap<String, Supplier<Integer>> vec1i_uniformMap = new Object2ReferenceOpenHashMap<>();

    public static Object2ReferenceOpenHashMap<String, Supplier<Float>> vec1f_uniformMap = new Object2ReferenceOpenHashMap<>();
    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> vec2f_uniformMap = new Object2ReferenceOpenHashMap<>();
    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> vec3f_uniformMap = new Object2ReferenceOpenHashMap<>();
    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> vec4f_uniformMap = new Object2ReferenceOpenHashMap<>();

    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> mat4f_uniformMap = new Object2ReferenceOpenHashMap<>();

    public static Object2ReferenceOpenHashMap<String, Supplier<MappedBuffer>> floatArr_uniformMap = new Object2ReferenceOpenHashMap<>();

    public static void setupDefaultUniforms() {

        mat4f_uniformMap.put("ModelViewMat", VRenderSystem::getModelViewMatrix);
        mat4f_uniformMap.put("ProjMat", VRenderSystem::getProjectionMatrix);
        mat4f_uniformMap.put("MVP", VRenderSystem::getMVP);
        mat4f_uniformMap.put("TextureMat", VRenderSystem::getTextureMatrix);
        mat4f_uniformMap.put("ExternalLodCombinedMatrix", ExternalTerrainRenderBridge::getCombinedMatrix);
        floatArr_uniformMap.put("ExternalLodCellOrigins", net.vulkanmod.api.CalderaBridge::getCellOrigins);

        vec1i_uniformMap.put("EndPortalLayers", () -> 15);
        vec1i_uniformMap.put("FogShape", () -> RenderSystem.getShaderFogShape().getIndex());

        vec1f_uniformMap.put("FogStart", RenderSystem::getShaderFogStart);
        vec1f_uniformMap.put("FogEnd", RenderSystem::getShaderFogEnd);
        vec1f_uniformMap.put("LineWidth", RenderSystem::getShaderLineWidth);
        vec1f_uniformMap.put("GameTime", RenderSystem::getShaderGameTime);
        vec1f_uniformMap.put("SunAngle", () -> {
            net.minecraft.client.Minecraft mc = net.minecraft.client.Minecraft.getInstance();
            if (mc.level == null) return 0.0f;
            return VRenderSystem.smoothTimeOfDay(mc) * (float) (Math.PI * 2.0);
        });
        vec1f_uniformMap.put("GlintAlpha", RenderSystem::getShaderGlintAlpha);
        vec1f_uniformMap.put("AlphaCutout", () -> VRenderSystem.alphaCutout);
        vec1f_uniformMap.put("SableSkyLightScale", () -> VRenderSystem.sableSkyLightScale);
        vec1f_uniformMap.put("SableEnableNormalLighting", () -> VRenderSystem.sableEnableNormalLighting);
        vec1f_uniformMap.put("PbrDebug", () -> net.vulkanmod.Initializer.CONFIG.pbrDebugNormals ? 1.0f : 0.0f);
        vec1f_uniformMap.put("CamilleActive", () -> {
            var cfg = net.vulkanmod.Initializer.CONFIG;
            return cfg.shadersEnabled && cfg.isCamille() ? 1.0f : 0.0f;
        });

        mat4f_uniformMap.put("FogInvMVPMat", VRenderSystem::getCapturedInverseMVP);
        mat4f_uniformMap.put("FogMVPMat", VRenderSystem::getCapturedMVP);
        mat4f_uniformMap.put("FogPrevMVP", VRenderSystem::getCapturedPrevMVP);
        mat4f_uniformMap.put("FogShadowMVP0", VRenderSystem::getCapturedShadowMVP0);
        mat4f_uniformMap.put("FogShadowMVP1", VRenderSystem::getCapturedShadowMVP1);
        mat4f_uniformMap.put("FogShadowMVP2", VRenderSystem::getCapturedShadowMVP2);
        vec3f_uniformMap.put("FogShadowSplits", VRenderSystem::getCapturedShadowSplits);
        vec1f_uniformMap.put("FogShadowResolution", () -> (float) net.vulkanmod.vulkan.pass.ShadowMap.cascadeResolution());
        vec3f_uniformMap.put("FogShadowCameraPos", VRenderSystem::getCapturedShadowCameraPos);
        vec1f_uniformMap.put("FogShadowIntensity", VRenderSystem::getCapturedShadowIntensity);
        vec3f_uniformMap.put("FogCameraPos", VRenderSystem::getCapturedCameraPos);
        vec3f_uniformMap.put("FogPrevCameraPos", VRenderSystem::getCapturedPrevCameraPos);
        vec3f_uniformMap.put("FogSunDir", VRenderSystem::getCapturedSunDir);

        vec1f_uniformMap.put("AaMode", () -> (float) net.vulkanmod.Initializer.CONFIG.aaMode);
        vec1f_uniformMap.put("FogColoredShadows", () -> net.vulkanmod.Initializer.CONFIG.coloredShadows ? 1.0f : 0.0f);

        vec1f_uniformMap.put("WindTime", VRenderSystem::getWindTime);
        vec1f_uniformMap.put("WindStrength", () -> {
            var cfg = net.vulkanmod.Initializer.CONFIG;
            return cfg.windEnabled && cfg.shadersEnabled && cfg.isCamille() ? cfg.windStrength : 0.0f;
        });
        vec3f_uniformMap.put("CameraWorldPos", VRenderSystem::getCapturedCameraPos);

        vec2f_uniformMap.put("ScreenSize", VRenderSystem::getScreenSize);

        vec3f_uniformMap.put("Light0_Direction", () -> VRenderSystem.lightDirection0);
        vec3f_uniformMap.put("Light1_Direction", () -> VRenderSystem.lightDirection1);
        vec3f_uniformMap.put("ChunkOffset", () -> VRenderSystem.ChunkOffset);

        vec4f_uniformMap.put("ColorModulator", VRenderSystem::getShaderColor);
        // [DELTA] L2 (2026-10-19): origen de la caja de ocupacion (grilla de L1) para el DDA del
        // fragment. TIENE que registrarse ACA y no en la primera subida: `AlignedStruct` resuelve el
        // supplier cuando se CONSTRUYE el pipeline (al arrancar), asi que registrarlo en el primer frame
        // llega tarde. Medido con crash report:
        //   NullPointerException: "this.values" is null
        //     at layout.Uniform.update(Uniform.java:47) <- AlignedStruct.update <- bindSets
        vec4f_uniformMap.put("u_OrgGrid", team.visceral.organellium.render.lighting.VoxelOccupancyTexture::org);
        // [DELTA] C2 (2026-10-19): el origen de la caja del CAMPO. Tiene que estar en el mapa ANTES de que
        // se construyan los pipelines (`Renderer.init` llama a esto antes de `pipelineManager.initialize`)
        // o el supplier llega tarde y el uniform queda en null (crash medido: "this.values is null").
        vec4f_uniformMap.put("u_OrgField", team.visceral.organellium.render.lighting.OrganelliumField::org);
        // [DELTA] F0 (2026-10-19): la MISMA origen de la caja, en SECCIONES DE MUNDO. El shader
        // muestrea el campo por posicion de mundo y el indice del ANILLO depende de la seccion de
        // mundo: con esta origen (entera y exacta) no hace falta la camara => la luz no se corre un
        // bloque en el borde de seccion. Mismo patron que `u_OrgField`: los TRES lugares (campo Java +
        // esta entrada + miembro GLSL) o ninguno.
        vec4f_uniformMap.put("u_OrgFieldSec", team.visceral.organellium.render.lighting.OrganelliumField::orgSec);
        // [DELTA] C2-fix (2026-10-19): 1 = el campo es dueno del nivel de bloque => el VERTEX del
        // terreno muestrea la COLUMNA DE CIELO de la tabla. Sin este flag el kill-switch del campo
        // dejaria el mundo sin luz de bloque (el terreno ya no la lee).
        vec1f_uniformMap.put("u_FieldSky",
                () -> team.visceral.organellium.render.lighting.OrganelliumField.SAMPLE ? 1.0f : 0.0f);
        // [DELTA] 2026-10-19: escala del POM (paralaje) del terreno. Mismo mecanismo que `u_FieldSky`:
        // un float del FragmentUbo. Va en ESTE mapa (no en el de vec4) porque el espejo Java lo declara
        // como `float` y std140 lo deja en un solo slot. Ver `PomScale`.
        vec1f_uniformMap.put("u_OrgPom", team.visceral.organellium.render.chunk.PomScale::value);
        // [DELTA] D0 (2026-11-24): LAS CUATRO PERILLAS DE OSCURIDAD. Van en este mapa (no en el de
        // vec4) porque el espejo Java las declara como `float` y std140 las deja en ranuras
        // consecutivas al final del bloque del VERTICE del terreno (`TerrainPipelineBase.VertexUbo`).
        // El valor sale de `Oscuridad.params()`, que lo resuelve UNA vez por dimension. (o_-)
        vec1f_uniformMap.put("u_OrgNoche",
                () -> team.visceral.organellium.render.lighting.Oscuridad.params().getFloat(0));
        vec1f_uniformMap.put("u_OrgCuevas",
                () -> team.visceral.organellium.render.lighting.Oscuridad.params().getFloat(4));
        vec1f_uniformMap.put("u_OrgGamma",
                () -> team.visceral.organellium.render.lighting.Oscuridad.params().getFloat(8));
        vec1f_uniformMap.put("u_OrgOscuridad",
                () -> team.visceral.organellium.render.lighting.Oscuridad.params().getFloat(12));
        // [DELTA] LUMINA (2026-11-30): CUANTOS TAPS LEE EL VERTICE DEL TERRENO (x = 8 identidad, 4, 1).
        // Va en el mapa de vec4 (espejo Java `Vector4f u_OrgTaps`) y lo leen SOLO terrain.vsh y
        // terrain_fade.vsh (`ORG_TAPS_VERTICE`): las entidades necesitan los 8 corners para la
        // derivada y la niebla quiere el muestreo suave. (o_-)
        vec4f_uniformMap.put("u_OrgTaps",
                team.visceral.organellium.render.lighting.OrganelliumField::tapsBuf);
        // [DELTA] VITRINA LIT (2026-12-20): origen de la seccion cacheada de BE relativo a la camara.
        // Se registra ACA por nombre (se resuelve al construir el pipeline); lo escribe
        // `VitrinaAlmacen.dibujar` por seccion visible y lo devuelve a 0 al terminar. (o_-)
        vec4f_uniformMap.put("u_OrgEntityOffset",
                team.visceral.organellium.render.be.VitrinaAlmacen::offsetBuf);
    // [DELTA] F-SUN (2026-10-19): 1 = la sombra del sol/luna (el CSM del vendor) se aplica en el
    // terreno; 0 = apagado. Lo lee el fragment (los dos shaders del terreno).
    vec1f_uniformMap.put("u_OrgSunShadow", team.visceral.organellium.render.lighting.SunShadow::value);
        // [DELTA] (2026-10-30) LA NIEBLA DE VANILLA SE APAGA cuando la nuestra (en la GPU) esta
        // encendida: si no, las dos se SUMAN (lo reporto el General: "no reemplaza la vanilla").
        // POR QUE NO EL `ViewportEvent.RenderFog`: el pipeline Vulkan no llama a
        // `FogRenderer.setupFog` => el evento de NeoForge nunca se dispara. El alfa del FogColor es
        // el multiplicador de la niebla en todos los shaders del vendor => alfa 0 = sin niebla.
        vec4f_uniformMap.put("FogColor", team.visceral.organellium.render.fog.Niebla::fogColorVendor);
        vec4f_uniformMap.put("ExternalLodModelOffsetAndYOffset", ExternalTerrainRenderBridge::getModelOffsetAndYOffset);
        vec4f_uniformMap.put("ExternalLodRenderParams", ExternalTerrainRenderBridge::getRenderParams);
        vec4f_uniformMap.put("ExternalLodFogColor", net.vulkanmod.api.CalderaBridge::getFogColor);
        vec4f_uniformMap.put("ExternalLodFogParams", net.vulkanmod.api.CalderaBridge::getFogParams);

        vec4f_uniformMap.put("VsrInputInfo", net.vulkanmod.render.vsr.Vsr::getInputInfo);
        vec4f_uniformMap.put("VsrOutputInfo", net.vulkanmod.render.vsr.Vsr::getOutputInfo);
        vec4f_uniformMap.put("VsrUvBounds", net.vulkanmod.render.vsr.Vsr::getUvBounds);
        vec4f_uniformMap.put("VsrParams", net.vulkanmod.render.vsr.Vsr::getParams);
        vec4f_uniformMap.put("VsrJitter", net.vulkanmod.render.vsr.Vsr::getJitter);

        // [DELTA] DepthEdgeAA v5: params del present guiado por profundidad
        // (enable/edgeBlocksLow/edgeBlocksHigh/CURV_NOISE + A/B de la linealizacion
        // y modo debug). Solo lo lee depth_edge_present.fsh.
        vec4f_uniformMap.put("DepthEdgeParams", net.vulkanmod.render.aa.DepthEdgeUniforms::params);
        vec4f_uniformMap.put("DepthEdgeProj", net.vulkanmod.render.aa.DepthEdgeUniforms::proj);
        // [DELTA] AA v6: kernel gaussiano (radio px / sigma / strength) del nivel del menu.
        vec4f_uniformMap.put("DepthEdgeKernel", net.vulkanmod.render.aa.DepthEdgeUniforms::kernel);
        // [DELTA PlaneEdgeAA 2026-10-14] mascara por identidad de plano: enable + umbral
        // de escalon + perpendiculares + debug. Solo lo lee msaa_select.fsh.
        vec4f_uniformMap.put("PlaneEdgeParams", net.vulkanmod.render.aa.DepthEdgeUniforms::plane);
        // [DELTA 2026-10-14] FxaaFlags: 5o vec4 del UBO de fxaa.fsh (fusion HQAA).
        vec4f_uniformMap.put("FxaaFlags", net.vulkanmod.render.aa.DepthEdgeUniforms::fxaaFlags);

        // [DELTA] (2026-10-30) LA NIEBLA (el pase de pantalla completa, docs/plans/niebla-gpu.md):
        // los tres vec4 del UBO de niebla.fsh. Se registran ACA (y no en la primera subida):
        // `AlignedStruct` resuelve el supplier al CONSTRUIR el pipeline (al arrancar) => registrarlo
        // mas tarde llega tarde y el uniform queda en null (el crash medido de "this.values is
        // null"). Mismo patron que `u_OrgGrid`.
        vec4f_uniformMap.put("NieblaParams", team.visceral.organellium.render.fog.NieblaUniforms::params);
        vec4f_uniformMap.put("NieblaAire", team.visceral.organellium.render.fog.NieblaUniforms::aire);
        vec4f_uniformMap.put("NieblaCamara", team.visceral.organellium.render.fog.NieblaUniforms::camara);
        // [DELTA] (2026-10-30) EL RAYO y la LINEALIZACION de la niebla. NO es el global
        // `FogInvMVPMat` (el del TAA): con nuestra config nadie lo captura => llegaba en cero, su
        // inversa salia NaN y la niebla no se aplicaba (MEDIDO 30-10). Con los angulos de la camara
        // y la linealizacion estandar no hace falta ninguna matriz.
        vec4f_uniformMap.put("NieblaRayo", team.visceral.organellium.render.fog.NieblaUniforms::rayo);
        vec4f_uniformMap.put("NieblaAB", team.visceral.organellium.render.fog.NieblaUniforms::ab);
        // [DELTA] (2026-10-30) N3-SIMPLE: LA LUZ QUE IRRADIA LA NIEBLA (la fuerza y su alcance).
        // OJO: TODO miembro nuevo del UBO de la niebla tiene que estar AQUI, por nombre: si no, el
        // uniform llega con el supplier a null y el pase falla en el primer frame con
        // "this.values is null" (el sintoma es "no hay niebla"). MEDIDO 30-10. (o_o)
        vec4f_uniformMap.put("NieblaLuz", team.visceral.organellium.render.fog.NieblaUniforms::luz);
        // [DELTA] (2026-11-01) FASE 3: EL SOL (la dispersion Henyey-Greenstein). TODO miembro
        // nuevo del UBO tiene que estar aqui POR NOMBRE (landmine N18: si no, el uniform llega con
        // el supplier a null y el pase falla en el primer frame con "this.values is null").
        vec4f_uniformMap.put("NieblaSol", team.visceral.organellium.render.fog.NieblaUniforms::sol);
        vec4f_uniformMap.put("NieblaSolColor", team.visceral.organellium.render.fog.NieblaUniforms::solColor);

        // [DELTA] L2-Vulkan (2026-10-19): LUZ DINAMICA/COLOREADA en el UBO de Vulkan. Los dos vec4
        // van AL FINAL del bloque `layout(binding = 1) uniform UBO` del fragment del terreno (y de
        // cualquier otro shader que los declare con esos nombres):
        //   u_DynLight       xyz = fuente en MUNDO RELATIVO A CAMARA (SIN rotar), w = intensidad (0 = inerte)
        //   u_DynLightParams x = radio en bloques, yzw = color rgb
        // El valor se refresca UNA vez por frame (feed del backend Vulkan); el supplier solo devuelve
        // el buffer. Nombres EXACTOS: `Uniform.setSupplier` (layout/Uniform.java:23-32) resuelve el
        // supplier por NOMBRE contra estos mapas, y `PipelineFactory` arma el struct por reflexion de
        // los campos de la clase @Ubo => nombre aca == nombre del campo Java == nombre en el GLSL.
        // OJO: el espacio lo fija el shader que lo consume (ver DynLightUniforms); NO es view space.
        vec4f_uniformMap.put("u_DynLight", net.vulkanmod.render.lighting.DynLightUniforms::dynLight);
        vec4f_uniformMap.put("u_DynLightParams", net.vulkanmod.render.lighting.DynLightUniforms::dynLightParams);
        // [DELTA] L2-Vulkan multi-fuente (2026-10-19): los DOS arrays paralelos de las K = 8 fuentes
        // mas cercanas. Se registran en `floatArr_uniformMap` (NO en vec4f): un array de vec4 en
        // std140 se espeja como `float[]` + `@Uniform(count = 32)` (ver ExternalLodCellOrigins), y
        // `AlignedStruct` lo trata como un bloque `float_array` (align 16 B, 128 B) = `vec4[8]`.
        floatArr_uniformMap.put("u_DynLightArray", net.vulkanmod.render.lighting.DynLightUniforms::dynLightArray);
        floatArr_uniformMap.put("u_DynLightParamsArray", net.vulkanmod.render.lighting.DynLightUniforms::dynLightParamsArray);

        // [DELTA] L3-Vulkan: UBOs del post-proceso Dual-Kawase (glow/bloom). Los leen
        // kawase_down.fsh (umbral de brillo) y kawase_composite.fsh (ganancias + ON/OFF).
        vec4f_uniformMap.put("KawaseParams", net.vulkanmod.render.post.KawaseUniforms::params);
        vec4f_uniformMap.put("KawaseComposite", net.vulkanmod.render.post.KawaseUniforms::composite);

        // [DELTA] GRANO (2026-12-19): el UBO del pase de dither (x/y = 1/tamano, z = fuerza LSB).
        // Se registra ACA por nombre (mismo contrato que la niebla: se resuelve al construir el
        // pipeline, no en el primer frame). (o_-)
        vec4f_uniformMap.put("GranoParams", team.visceral.organellium.render.post.Grano::uniform);

    }
}
