// [DELTA] F0 (2026-10-19): gate OFFLINE de los shaders del CAMPO DE IRRADIANCIA y del terreno.
// El compute `field_bake.csh` y los shaders del terreno se compilan SOLO en runtime (shaderc via
// LWJGL), asi que un error de GLSL aparece al lanzar el cliente (y el cliente no se puede lanzar en
// el flujo de verificacion). Este test los compila con el MISMO compilador que usa `PipelineFactory`
// y `ComputePipeline` en runtime.
// Mismo patron que `DepthEdgePresentShaderTest` (los natives de shaderc solo existen en Windows:
// fuera de ahi el test se omite con `Assumptions`).
package team.visceral.organellium.render.lighting;

import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FieldShadersCompileTest {

    private static final String BAKE = "/assets/vulkanmod/shaders/basic/field_bake/field_bake";
    // [DELTA] P2 (2026-10-20): EL SPLAT de la luz dinamica (el compute que mete la luz de la mano en
    // el mismo volumen que la del mundo). Se compila aqui por lo mismo que el horneado: un error de
    // GLSL en un .csh solo aparece al lanzar el cliente.
    private static final String SPLAT = "/assets/vulkanmod/shaders/basic/field_splat/field_splat";
    /** [DELTA] (2026-11-14) el difuminado del composito (la sombra suave que no se filtra). */
    private static final String BLUR = "/assets/vulkanmod/shaders/basic/field_blur/field_blur";
    // [DELTA] P3 (2026-10-20): EL FAR TIER (el compute del grafo de celdas con la propagacion).
    private static final String FAR = "/assets/vulkanmod/shaders/basic/field_far/field_far";
    // [DELTA] P7.4 (2026-10-20): EL REBOTE (el compute que junta la luz de las celdas vecinas: la que
    // dobla una esquina). Se compila aqui por lo mismo que los demas: un error de GLSL en un .csh
    // solo aparece al lanzar el cliente.
    private static final String BOUNCE = "/assets/vulkanmod/shaders/basic/field_bounce/field_bounce";
    // [DELTA] P4 (2026-10-20): los dos computes del CACHE (la subida de una seccion y el readback).
    private static final String UPLOAD = "/assets/vulkanmod/shaders/basic/field_upload/field_upload";
    private static final String READBACK = "/assets/vulkanmod/shaders/basic/field_readback/field_readback";
    // [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (el compute que proyecta la silueta de
    // cada entidad a lo largo de la luz que la ilumina).
    private static final String SHADOW = "/assets/vulkanmod/shaders/basic/field_shadow/field_shadow";
    /** [DELTA] (2026-11-14) la escalera por profundidad. */
    private static final String LADDER = "/assets/vulkanmod/shaders/basic/field_ladder/field_ladder";
    private static final String TERRAIN = "/assets/vulkanmod/shaders/basic/terrain/terrain";
    private static final String TERRAIN_FADE = "/assets/vulkanmod/shaders/basic/terrain/terrain_fade";

    @Test
    void fieldBakeComputesToSpirv() {
        assumeWindows();
        compile(BAKE + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    @Test
    void fieldSplatComputesToSpirv() {
        assumeWindows();
        compile(SPLAT + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    /** [DELTA] (2026-11-14) el blur del composito compila (es la via de la sombra suave). (o_-) */
    @Test
    void fieldBlurComputesToSpirv() {
        assumeWindows();
        compile(BLUR + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    @Test
    void fieldFarComputesToSpirv() {
        assumeWindows();
        compile(FAR + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    @Test
    void fieldBounceComputesToSpirv() {
        assumeWindows();
        compile(BOUNCE + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    @Test
    void fieldShadowComputesToSpirv() {
        assumeWindows();
        compile(SHADOW + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    /**
     * [DELTA] (2026-11-14) LA ESCALERA POR PROFUNDIDAD: el compute nuevo tiene que compilar a SPIR-V.
     *
     * <p>Es el unico gate barato que tiene: el kernel no se puede probar en JUnit (necesita la GPU y
     * el atlas), y un error de GLSL aqui deja la escalera MUDA sin un solo error en el log del juego
     * (el pipeline no se crea y el `catch` lo cuenta). (o_-)</p>
     */
    @Test
    void fieldLadderComputesToSpirv() {
        assumeWindows();
        compile(LADDER + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    @Test
    void cacheShadersCompileToSpirv() {        assumeWindows();
        compile(UPLOAD + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
        compile(READBACK + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    @Test
    void terrainShadersCompileToSpirv() {
        assumeWindows();
        compile(TERRAIN + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(TERRAIN + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    @Test
    void terrainFadeShadersCompileToSpirv() {
        assumeWindows();
        compile(TERRAIN_FADE + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile(TERRAIN_FADE + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    private static void assumeWindows() {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
    }

    /**
     * Compila como lo hace `ComputePipeline`/`PipelineFactory` en runtime: una falla de GLSL ahi
     * lanza RuntimeException con el mensaje de shaderc -> el test falla con ese texto.
     */
    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
