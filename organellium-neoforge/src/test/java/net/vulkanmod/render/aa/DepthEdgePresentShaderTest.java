// [DELTA] DepthEdgeAA: gate OFFLINE de los shaders del present (vsh + fsh) con el
// MISMO compilador (shaderc via LWJGL) que PipelineFactory usa en runtime. Sin este
// test, un error de GLSL solo apareceria al lanzar el cliente con el flag ON (no se
// puede lanzar cliente en el flujo de verificacion).
// Los natives de shaderc/lwjgl se agregan como testRuntimeOnly en build.gradle.kts;
// fuera de Windows el test se omite (Assumptions) porque ahi no estan.
package net.vulkanmod.render.aa;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DepthEdgePresentShaderTest {

    private static final String BASE =
            "/assets/vulkanmod/shaders/basic/depth_edge_present/depth_edge_present";

    // [DELTA v13] MSAA + seleccion: mismo gate offline para el resolve con sampler2DMS.
    private static final String MSAA_BASE =
            "/assets/vulkanmod/shaders/basic/msaa_select/msaa_select";

    @Test
    void depthEdgePresentShadersCompileToSpirv() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");

        compile(BASE + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(BASE + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    @Test
    void msaaSelectShadersCompileToSpirv() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");

        compile(MSAA_BASE + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(MSAA_BASE + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    /**
     * Compila como lo hace PipelineFactory en runtime: una falla de GLSL ahi lanza
     * RuntimeException con el mensaje de shaderc -> el test falla con ese texto.
     */
    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
