// [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.tamiz;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): gate offline del compute del mesher de cubos
 * (`terrain_build.csh`): compila a SPIR-V. (o_-)
 */
class TamizBuildShadersTest {

    private static final String PATH = "/assets/vulkanmod/shaders/basic/tamiz_build/terrain_build.csh";

    @ParameterizedTest(name = "compila={0}")
    @ValueSource(strings = {"terrain_build"})
    void elMesherDeCubosCompila(String nombre) {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
        String source;
        try (InputStream in = TamizBuildShadersTest.class.getResourceAsStream(PATH)) {
            assertNotNull(in, "recurso no encontrado: " + PATH);
            source = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new RuntimeException(e);
        }
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShader(PATH, source, SPIRVUtils.ShaderKind.COMPUTE_SHADER);
        assertNotNull(spirv, "sin SPIR-V: " + nombre);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + nombre);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + nombre);
        spirv.free();
    }
}
