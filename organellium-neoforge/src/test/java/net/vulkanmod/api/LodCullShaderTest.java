// [DELTA] (2026-10-31) - Module: neoforge
//
// EL GATE OFFLINE DEL COMPUTE DEL CULL DEL LOD.
//
// POR QUE EXISTE: `lod_cull.csh` es el unico shader del cull y NO tenia ningun test. Un error de
// GLSL ahi no se ve hasta lanzar el cliente con la GPU, y en el flujo de verificacion el cliente no
// se lanza: el fallo se descubre en la captura del General (y entonces parece "el LOD no se ve",
// porque `LodCulling.isAvailable()` devuelve false y el cull queda apagado sin avisar).
//
// Y hoy importa mas que ayer: al kernel se le anadio el binding 5 (la cobertura medida) y una
// funcion `projectBox` con `out` params. Eso es exactamente el tipo de cambio que un compilador de
// GLSL rechaza y una lectura a ojo no.
//
// Se compila con el MISMO compilador que `PipelineFactory` usa en runtime (shaderc via LWJGL). Los
// natives son `testRuntimeOnly` y solo en Windows: fuera de ahi el test se OMITE (Assumptions), que
// es lo que hace el resto de gates de shaders del repo.
package net.vulkanmod.api;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LodCullShaderTest {

    /** La misma ruta que pide `LodCulling.ensurePipeline()` (sin extension). (o_-) */
    private static final String BASE = "/assets/vulkanmod/shaders/basic/lod_cull/lod_cull";

    /**
     * [DELTA] (2026-10-31) EL COMPUTE DEL CULL COMPILA.
     *
     * <p>Cubre las tres cosas que se anadieron hoy: el binding 5 (`coverage[]`), la funcion
     * `projectBox` con parametros `out` y el uso de `pyramid.w` como indice de cobertura. (o_-)</p>
     */
    @Test
    void lodCullComputeCompilesToSpirv() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");

        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(
                BASE + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);

        assertNotNull(spirv, "sin SPIR-V: " + BASE + ".csh");
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + BASE + ".csh");
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + BASE + ".csh");
        spirv.free();
    }
}
