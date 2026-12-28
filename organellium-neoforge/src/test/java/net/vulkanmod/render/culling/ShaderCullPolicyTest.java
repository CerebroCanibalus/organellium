// [DELTA] CULLING 2.0 (2026-12-20) - F3/F6: puerta de textos/cableado de shaders y modo conservador.
package net.vulkanmod.render.culling;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShaderCullPolicyTest {

    private static final Path SHADERS = Path.of("src/main/resources/assets/vulkanmod/shaders/basic");
    private static final Path JAVA = Path.of("src/main/java");

    @Test
    void kernelsCompartenLosMismosPlanosDeFrustum() throws Exception {
        String terrain = Files.readString(SHADERS.resolve("terrain_cull/terrain_cull.csh"));
        String lod = Files.readString(SHADERS.resolve("lod_cull/lod_cull.csh"));
        String[] planoTerrain = textoFrustum(terrain);
        String[] planoLod = textoFrustum(lod);
        assertEquals(planoTerrain[0], planoLod[0], "misma linea de planes");
        assertEquals(planoTerrain[1], planoLod[1], "mismo support del plano");
        assertTrue(terrain.contains("bool frustumVisible(vec3 mn, vec3 mx)"));
        assertTrue(lod.contains("bool frustumVisible(vec3 mn, vec3 mx)"));
        assertTrue(terrain.contains("CULL_OCCLUSION") && terrain.contains("occluded(mn, mx)"));
    }

    private static String[] textoFrustum(String shader) {
        StringBuilder planos = new StringBuilder();
        StringBuilder support = new StringBuilder();
        for (String linea : shader.split("\\R")) {
            String t = linea.trim();
            if (t.startsWith("vec4 planes[6]")) planos.append(t);
            if (t.startsWith("vec3 support = mix(mn, mx")) support.append(t);
        }
        return new String[]{planos.toString(), support.toString()};
    }

    @Test
    void publishGeometryEsPorTipoYElCullNoBorraElOpaco() throws Exception {
        String src = Files.readString(JAVA.resolve("net/vulkanmod/render/chunk/RenderSection.java"));
        assertTrue(src.contains("for (int type = 0; type < TerrainRenderType.VALUES.length; type++)"));
        assertTrue(src.contains("table.orFlags(slot, type, SectionTable.FLAG_HAS_GEOMETRY)"));
        assertTrue(src.contains("table.clearFlags(slot, type, SectionTable.FLAG_HAS_GEOMETRY)"));
        assertFalse(src.contains("int type = 0; // el registro por tipo"),
                "el defecto F4-B (bandera solo en type=0) no puede volver");
        String kernel = Files.readString(SHADERS.resolve("terrain_cull/terrain_cull.csh"));
        assertTrue(kernel.contains("(slot * bases.x + bases.w) * RECORD_UINTS"),
                "el kernel lee la bandera de SU tipo");
    }

    @Test
    void contratoF1F2YCacheSinOclusionEnLaClave() throws Exception {
        String seccion = Files.readString(JAVA.resolve("net/vulkanmod/render/chunk/RenderSection.java"));
        String grafo = Files.readString(JAVA.resolve("net/vulkanmod/render/chunk/graph/SectionGraph.java"));
        String area = Files.readString(JAVA.resolve("net/vulkanmod/render/chunk/ChunkArea.java"));
        String draw = Files.readString(JAVA.resolve("net/vulkanmod/render/chunk/buffer/DrawBuffers.java"));
        assertTrue(seccion.contains("public int lastFrame = -1;"), "F1: lastFrame a int");
        assertTrue(seccion.contains("CullFlags.UNKNOWN_OPEN && !this.isCompiled()"),
                "F1: seccion sin dato = 0xFF");
        assertFalse(grafo.contains("visibility |= INIT_VISIBILITY"), "F1: no se muta visibility");
        assertTrue(grafo.contains("CullFlags.DIRECTION_LIMIT"), "F1: tope de giros por flag");
        assertTrue(grafo.contains("CullFlags.GRAPH_ASYNC") && grafo.contains("SectionGraphWorker"),
                "F2: worker y kill-switch");
        assertFalse(area.contains("public void updateFrustum(VFrustum frustum)"),
                "F1: codigo muerto duplicado borrado");
        assertTrue(draw.contains("aplicarOclusion()"), "F3: oclusion aparte de la cache");
        assertFalse(draw.contains("&& !isTranslucent && !fadeFilter && !occlusionActive"),
                "F3: la oclusion ya no anula la cache");
        String bloom = Files.readString(JAVA.resolve("team/visceral/organellium/render/lighting/OrganelliumBloom.java"));
        String pass = Files.readString(JAVA.resolve("net/vulkanmod/vulkan/pass/DefaultMainPass.java"));
        assertTrue(bloom.contains("FrameDepth.usar(\"bloom\""), "F6: bloom declara su fuente");
        assertTrue(pass.contains("FrameDepth.usar(\"depth_edge_aa\""), "F6: DepthEdgeAA declara");
        assertTrue(pass.contains("FrameDepth.usar(\"taa\""), "F6: TAA declara");
        assertTrue(pass.contains("FrameDepth.usar(\"niebla\""), "F6: niebla declara");
        assertTrue(Files.readString(JAVA.resolve("team/visceral/organellium/render/chunk/TableDraw.java"))
                .contains("FrameDepth.usar(\"table_draw\""), "F6: TableDraw declara FRAME_DEPTH");
        assertTrue(Files.readString(JAVA.resolve("net/vulkanmod/api/LodCulling.java"))
                .contains("FrameDepth.usar(\"lod_cull\""), "F6: LodCull declara FRAME_DEPTH");
        assertTrue(Files.readString(JAVA.resolve("net/vulkanmod/render/chunk/WorldRenderer.java"))
                .contains("FrameDepth.usar(\"sombras\""), "F6: sombras declara CASCADA_SOMBRA");
    }

    @ParameterizedTest
    @CsvSource({
            "tableDraw, src/main/java/team/visceral/organellium/render/chunk/TableDraw.java, VisibilityState.conservative()",
            "caldera, src/main/java/net/vulkanmod/api/CalderaBridge.java, FrameDepth.publish(",
            "entidades, src/main/java/net/vulkanmod/render/culling/EntityCulling.java, VisibilityState.hizFresh(1)",
            "particulasMixin, src/main/java/net/vulkanmod/mixin/render/particle/ParticleEngineMixin.java, ParticleCull.visible(frustum",
            "particulas, src/main/java/net/vulkanmod/render/culling/ParticleCull.java, CullFlags.PARTICLES",
            "mainPass, src/main/java/net/vulkanmod/vulkan/pass/DefaultMainPass.java, CullFlags.HIZ_PER_FRAME"
    })
    void cableadoDeShadersYModoConservador(String nombre, String ruta, String esperado) throws Exception {
        String src = Files.readString(Path.of(ruta));
        boolean ok = src.contains(esperado);
        if (!ok && nombre.equals("particulas")) {
            ok = src.contains("CullFlags.PARTICLES");
        }
        assertTrue(ok, nombre + " debe contener: " + esperado);
    }
}
