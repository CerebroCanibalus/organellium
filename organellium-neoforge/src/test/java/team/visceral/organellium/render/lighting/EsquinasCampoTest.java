// [DELTA] LUMINA PERF (2026-12-21): EL GATE DEL ATLAS DE ESQUINAS.
//
// QUE VIGILA: el vertex del terreno deja de leer 8 texeles por vertice (medido ~0,93 ms de GPU en
// vista 24) y lee UNO del atlas de ESQUINAS cuando la tira `z` de `u_OrgTaps` vale 1. Tres formas
// de romperlo sin que se vea un error:
//   (a) que el compute `field_corner.csh` no compile (el pase no se crea y el atlas nunca se llena);
//   (b) que uno de los dos vertex del terreno no llame a `orgCampoTerreno` o no declare Sampler12
//       (la luz cambia segun el camino que se dibuja);
//   (c) que el flag por defecto cambie sin querer (MEDIDO 21-12: el atlas de esquinas NO compensa
//       - el `opaco` con 1 texel es el de siempre; ver la entrada de AGENTS.md -, asi que el
//       defecto es OFF con `-Dorganellium.light.field.corner=true` para re-medir).
// ASCII puro. (o_-)

package team.visceral.organellium.render.lighting;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EsquinasCampoTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");
    private static final Path TERRAIN_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path TERRAIN_FADE_VSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");
    private static final Path FIELD = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path PIPELINE_BASE = Path.of(
            "src/main/java/net/vulkanmod/rendergraph/radiance/pipeline/terrain/TerrainPipelineBase.java");
    private static final Path SELECTOR = Path.of(
            "src/main/java/net/vulkanmod/vulkan/texture/VTextureSelector.java");
    private static final Path SAMPLER_SLOT = Path.of(
            "src/main/java/net/vulkanmod/vulkan/shader/SamplerTextureSlot.java");

    private static String leer(Path p) throws IOException {
        assertTrue(Files.exists(p), "no existe " + p);
        return Files.readString(p, StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    private static String sinComentarios(Path p) throws IOException {
        return leer(p).replaceAll("(?m)//.*$", "").replaceAll("(?s)/\\*.*?\\*/", "");
    }

    /**
     * El compute del atlas de esquinas compila a SPIR-V (si no, el pase no existe y el atlas calla).
     * El fuente se lee del disco y se compila con `SPIRVUtils.compileShader`, igual que en runtime. (o_-)
     */
    @Test
    void elAtlasDeEsquinasCompilaASpirv() throws IOException {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
        String constPath = "/assets/vulkanmod/shaders/basic/field_corner/field_corner";
        String fuente = leer(Path.of("src/main/resources" + constPath + ".csh"));
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShader(constPath, fuente,
                SPIRVUtils.ShaderKind.COMPUTE_SHADER);
        assertNotNull(spirv, "sin SPIR-V: field_corner");
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: field_corner");
        spirv.free();
    }

    /** Los DOS vertex usan el camino de esquinas y el include cae al de siempre sin fresco. (o_-) */
    @Test
    void losDosVertexDelTerrenoLeenLaEsquinaYDeclaranElSampler() throws IOException {
        for (Path p : new Path[] {TERRAIN_VSH, TERRAIN_FADE_VSH}) {
            String src = sinComentarios(p);
            int include = src.indexOf("#include \"organellium_field.glsl\"");
            int define = src.indexOf("#define ORG_ESQUINAS");
            int sampler = src.indexOf("layout (binding = 12) uniform usampler2D Sampler12;");
            assertTrue(define >= 0 && define < include, p.getFileName() + ": ORG_ESQUINAS va antes del include");
            assertTrue(sampler >= 0 && sampler < include,
                    p.getFileName() + ": Sampler12 se declara antes del include (lo usa la funcion)");
            assertTrue(src.contains("vec4 fld = orgCampoTerreno(preWavePos);"),
                    p.getFileName() + ": la composicion tiene que leer el campo por orgCampoTerreno");
            assertFalse(src.contains("ABLACION TEMPORAL"), p.getFileName() + ": quedo una ablacion");
        }
        String inc = sinComentarios(INCLUDE);
        assertTrue(inc.contains("#ifdef ORG_ESQUINAS") && inc.contains("vec4 orgCampoTerreno(vec3 blockWorld)"),
                "el include tiene que exponer orgCampoTerreno guardado por ORG_ESQUINAS");
        int fn = inc.indexOf("vec4 orgCampoTerreno(vec3 blockWorld)");
        int fallback = inc.indexOf("if (u_OrgTaps.z < 0.5)", fn);
        assertTrue(fallback > fn && inc.indexOf("return orgFieldMaskTerreno(blockWorld);", fn) < fn + 400,
                "sin atlas fresco (u_OrgTaps.z < 0.5) tiene que caer al camino de 8 taps");
    }

    /** El sampler, el selector y el campo dicen lo mismo y el flag es OFF por defecto. (o_-) */
    @Test
    void elSamplerYElFlagEstanCableados() throws IOException {
        String base = sinComentarios(PIPELINE_BASE);
        assertTrue(base.contains("@Sampler(binding = 12) int Sampler12;"),
                "TerrainPipelineBase tiene que declarar Sampler12 en el binding 12");
        assertTrue(sinComentarios(SELECTOR).contains("SIZE = 13"), "VTextureSelector.SIZE tiene que ser 13");
        assertTrue(sinComentarios(SAMPLER_SLOT).contains("case \"Sampler12\" -> 12;"),
                "SamplerTextureSlot tiene que mapear Sampler12 -> 12");
        String field = sinComentarios(FIELD);
        assertTrue(field.contains("getBoolean(\"organellium.light.field.corner\", false)"),
                "el flag del atlas de esquinas tiene que estar OFF por defecto (medido: no compensa)");
        assertTrue(field.contains("TAPS_BUF.putFloat(8, esquinasFrescas ? 1.0f : 0.0f);"),
                "la tira z de u_OrgTaps tiene que publicar si el atlas esta fresco");
        assertTrue(field.contains("VTextureSelector.bindOwnedTexture(SLOT_ESQUINAS, esquinas);"),
                "el atlas de esquinas se bindea en su slot cada frame");
    }
}
