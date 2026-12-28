// [DELTA] MERMA F4 (2026-12-22) - Module: neoforge
//
// Gate offline de los shaders de MERMA: compilan a SPIR-V con el mismo compilador que runtime
// y llevan el sesgo de mip/cutout por distancia (F4). (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class MermaLodShadersTest {

    private static final String TEX = "/assets/vulkanmod/shaders/basic/external_lod_tex/lod_tex";
    private static final String AGUA =
            "/assets/vulkanmod/shaders/basic/external_lod_water_tex/lod_water_tex";

    @Test
    void losShadersDeMermaCompilanConLodDeTextura() throws Exception {
        Assumptions.assumeTrue(System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
                .contains("win"), "natives de shaderc solo en Windows (o_-)");
        compile(TEX + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(TEX + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
        compile(AGUA + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(AGUA + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
        String fsh = fuente(TEX + ".fsh");
        String agua = fuente(AGUA + ".fsh");
        assertTrue(fsh.contains("orgMip") && fsh.contains("orgCut") && fsh.contains("orgLejos")
                        && fsh.contains("orgFadeOut"),
                "lod_tex.fsh debe llevar sesgo de mip, cutout, promedio y fade-out entre bandas (o_-)");
        assertTrue(agua.contains("orgMip") && agua.contains("orgLejos")
                        && agua.contains("orgFadeOut"),
                "lod_water_tex.fsh debe llevar sesgo de mip, promedio y fade-out entre bandas (o_-)");
        // [DELTA] MERMA (2026-12-24): el dither de las bandas es ordenado 4x4 (Bayer) con fase
        // temporal, no ruido IGN de 1 bit pegado a la pantalla. (o_-)
        assertTrue(fsh.contains("lod_dither(gl_FragCoord.xy") && agua.contains("lod_dither(gl_FragCoord.xy"),
                "los dos fsh usan lod_dither (Bayer 4x4 + fase temporal)");
        assertTrue(!fsh.contains("52.9829189") && !agua.contains("52.9829189"),
                "sin ruido IGN en los shaders de MERMA");
        // [DELTA] MERMA (2026-12-24): la aparicion de teselas nuevas usa el MISMO dither Bayer
        // 4x4 fijo (sin fase) que el fade de chunks de vanilla, por celda (vFadeIn). (o_-)
        assertTrue(fsh.contains("vFadeIn") && agua.contains("vFadeIn"),
                "los dos fsh reciben el alpha de aparicion por celda");
        assertTrue(fsh.contains("lod_bayer4_fijo(gl_FragCoord.xy")
                        && agua.contains("lod_bayer4_fijo(gl_FragCoord.xy"),
                "la aparicion usa el Bayer 4x4 fijo de los chunks vanilla");
        String vsh = fuente(TEX + ".vsh");
        assertTrue(vsh.contains("vFadeIn") && vsh.contains("ExternalLodCellOrigins[gl_InstanceIndex].w"),
                "el vsh lee el alpha de la celda y del push constant");
    }

    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free(); // (o_-)
    }

    private static String fuente(String path) throws Exception {
        try (InputStream is = MermaLodShadersTest.class.getResourceAsStream(path)) {
            assertNotNull(is, "recurso no encontrado: " + path);
            return new String(is.readAllBytes(), StandardCharsets.UTF_8); // (o_-)
        }
    }
}
