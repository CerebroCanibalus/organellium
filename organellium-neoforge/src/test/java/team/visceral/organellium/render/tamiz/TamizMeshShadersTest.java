// [DELTA] TAMIZ T2 MESH (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.tamiz;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] TAMIZ T2 MESH (2026-12-25): gate offline de los shaders task/mesh del terreno.
 *
 * <p>El pipeline task/mesh no se puede ejecutar en la GTX 1060 (sin VK_EXT_mesh_shader), pero un
 * error de GLSL en `GL_EXT_mesh_shader` se detecta igual compilando con el MISMO shaderc que usa
 * el runtime (mismo patron que `LodCullShaderTest`/`NieblaShadersCompileTest`). Cubre la sintaxis
 * de `taskPayloadSharedEXT`, `gl_TaskCountEXT`, `gl_MeshVerticesEXT`, `gl_PrimitiveTriangleIndicesEXT`
 * y `SetMeshOutputsEXT`, y el vertex fetch por SSBO del formato comprimido. (o_-)</p>
 */
class TamizMeshShadersTest {

    private static final String BASE = "/assets/vulkanmod/shaders/basic/tamiz_mesh/terrain_mesh";

    @Test
    void taskYMeshCompilanASpirv() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");

        compile(BASE + ".task", SPIRVUtils.ShaderKind.TASK_SHADER);
        compile(BASE + ".mesh", SPIRVUtils.ShaderKind.MESH_SHADER);
        compile(BASE + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER); // (o_-)
    }

    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
