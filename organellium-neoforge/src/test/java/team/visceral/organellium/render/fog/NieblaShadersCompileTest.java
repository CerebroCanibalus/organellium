// [DELTA] (2026-10-30) - Module: neoforge
//
// GATE OFFLINE DE LOS SHADERS DE LA NIEBLA (docs/plans/niebla-gpu.md).
//
// El pase de niebla se compila SOLO en runtime (shaderc via LWJGL), asi que un error de GLSL
// aparece al lanzar el cliente (y el cliente no se puede lanzar en el flujo de verificacion).
// Este test los compila con el MISMO compilador que usa `PipelineFactory` en runtime.
// Mismo patron que `FieldShadersCompileTest` (los natives de shaderc solo existen en Windows:
// fuera de ahi el test se omite con `Assumptions`).
package team.visceral.organellium.render.fog;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class NieblaShadersCompileTest {

    private static final String NIEBLA = "/assets/vulkanmod/shaders/basic/niebla/niebla";

    @Test
    void nieblaShadersCompileToSpirv() {
        assumeWindows();
        compile(NIEBLA + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(NIEBLA + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    private static void assumeWindows() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
    }

    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
