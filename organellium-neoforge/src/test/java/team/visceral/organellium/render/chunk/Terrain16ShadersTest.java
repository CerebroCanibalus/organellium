// [DELTA] TAMIZ T3 VERTICE16 (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.chunk;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import net.vulkanmod.vulkan.shader.ShaderDefines;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): gate offline de los vertex shaders de terreno con
 * `#define ORG_TERRAIN16 1` (entrada unica `uvec4 V16` + `vertice16.glsl`). Compila las DOS
 * variantes (16 B y 20 B) con el mismo shaderc del runtime para que el kill-switch no deje un
 * shader roto. (o_-)
 */
class Terrain16ShadersTest {

    private static final String B = "/assets/vulkanmod/shaders/";
    private static final String[] VSH = {
            B + "basic/terrain/terrain.vsh",
            B + "basic/terrain/terrain_fade.vsh",
            B + "basic/shadow_terrain/shadow_terrain.vsh",
            B + "basic/radiance_material/radiance_material.vsh",
            B + "sodium/block_shim.vsh"
    };

    @Test
    void vertexShadersDeTerrenoCompilanEnAmbasVariantes() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");

        final String sodium = "#define USE_VERTEX_COMPRESSION\n#define USE_FOG\n"
                + "#define SODIUM_MIP_BIAS 0.0\n#define SODIUM_ALPHA_CUTOFF 0.1";

        for (String path : VSH) {
            compile(path, sodium);
            compile(path, "#define ORG_TERRAIN16 1\n" + sodium);
        }
    }

    private static void compile(String path, String defines) {
        String source;
        try (InputStream in = Terrain16ShadersTest.class.getResourceAsStream(path)) {
            assertNotNull(in, "recurso no encontrado: " + path);
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShader(path,
                ShaderDefines.insertar(source, defines), SPIRVUtils.ShaderKind.VERTEX_SHADER);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
