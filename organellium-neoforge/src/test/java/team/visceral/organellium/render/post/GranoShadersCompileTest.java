// [DELTA] GRANO (2026-12-19) - Module: neoforge
//
// GATE OFFLINE DE LOS SHADERS DEL GRANO. El pase se compila SOLO en runtime (shaderc via LWJGL),
// asi que un error de GLSL apareceria al lanzar el cliente. Este test los compila con el MISMO
// compilador que usa `PipelineFactory` (mismo patron que NieblaShadersCompileTest). (o_-)
package team.visceral.organellium.render.post;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GranoShadersCompileTest {

    private static final String GRANO = "/assets/vulkanmod/shaders/basic/grano/grano";

    @Test
    void granoShadersCompileToSpirv() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
        compile(GRANO + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(GRANO + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
