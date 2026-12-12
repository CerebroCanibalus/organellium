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

    /** [DELTA] (2026-11-14) las ENTIDADES: leen el campo (Sampler6) y se sombrean por cara. */
    private static final String[] ENTIDADES = {
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_armor_cutout_no_cull/rendertype_armor_cutout_no_cull",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_cutout/rendertype_entity_cutout",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_cutout_no_cull/rendertype_entity_cutout_no_cull",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_cutout_no_cull_z_offset/rendertype_entity_cutout_no_cull_z_offset",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_decal/rendertype_entity_decal",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_no_outline/rendertype_entity_no_outline",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_smooth_cutout/rendertype_entity_smooth_cutout",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_solid/rendertype_entity_solid",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_translucent/rendertype_entity_translucent",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_translucent_cull/rendertype_entity_translucent_cull",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_entity_translucent_emissive/rendertype_entity_translucent_emissive",
        "/assets/vulkanmod/shaders/minecraft/core/rendertype_item_entity_translucent_cull/rendertype_item_entity_translucent_cull",
    };
    // [DELTA] P3 (2026-10-20): EL FAR TIER (el compute del grafo de celdas con la propagacion).
    private static final String FAR = "/assets/vulkanmod/shaders/basic/field_far/field_far";
    // [DELTA] P7.4 (2026-10-20): EL REBOTE (el compute que junta la luz de las celdas vecinas: la que
    // dobla una esquina). Se compila aqui por lo mismo que los demas: un error de GLSL en un .csh
    // solo aparece al lanzar el cliente.
    private static final String BOUNCE = "/assets/vulkanmod/shaders/basic/field_bounce/field_bounce";
    // [DELTA] P4 (2026-10-20): los dos computes del CACHE (la subida de una seccion y el readback).
    private static final String UPLOAD = "/assets/vulkanmod/shaders/basic/field_upload/field_upload";
    private static final String READBACK = "/assets/vulkanmod/shaders/basic/field_readback/field_readback";
    // [DELTA] S5-L128 (2026-11-23): el readback POR SECCION del cache (buffer compacto, lista de slots).
    private static final String READBACK_SEC =
            "/assets/vulkanmod/shaders/basic/field_readback_secciones/field_readback_secciones";
    // [DELTA] P8 (2026-10-21): LA SOMBRA DE LAS ENTIDADES (el compute que proyecta la silueta de
    // cada entidad a lo largo de la luz que la ilumina).
    private static final String SHADOW = "/assets/vulkanmod/shaders/basic/field_shadow/field_shadow";
    /** [DELTA] (2026-11-15) el reparto del tile horneado en los 8 bricks de la seccion (LUMINA dispersa). */
    private static final String BRICK_PACK = "/assets/vulkanmod/shaders/basic/brick_pack/brick_pack";
    // [DELTA] S5-V (2026-11-23): la LISTA del bloom. Es el consumidor que mas se ve afectado por la
    // validez de los slots, y hasta hoy no tenia gate offline: un error de GLSL ahi solo se veia al
    // abrir el cliente (y el bloom se apagaba en silencio). (⌒‿⌒)
    private static final String BLOOM_LIST = "/assets/vulkanmod/shaders/basic/bloom_list/bloom_list";
    // [DELTA] S5-V3 (2026-11-23): el SPLAT del bloom, que ahora muestrea la PROFUNDIDAD (binding 2).
    // Sin gate, un error de GLSL ahi solo se ve abriendo el cliente. (⌒‿⌒)
    private static final String BLOOM_SPLAT = "/assets/vulkanmod/shaders/basic/bloom_splat/bloom_splat";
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

    /** [DELTA] S5-V (2026-11-23): la lista del bloom (binding 3 = la validez). (o_-) */
    @Test
    void bloomListComputesToSpirv() {
        assumeWindows();
        compile(BLOOM_LIST + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    /** [DELTA] S5-V3 (2026-11-23): el splat con la profundidad (binding 2 = la oclusion). (o_-) */
    @Test
    void bloomSplatComputesToSpirv() {
        assumeWindows();
        compile(BLOOM_SPLAT + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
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

    @Test
    void cacheShadersCompileToSpirv() {        assumeWindows();
        compile(UPLOAD + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
        compile(READBACK + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
        compile(READBACK_SEC + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    /**
     * [DELTA] (2026-11-15) EL REPARTO EN BRICKS compila a SPIR-V.
     *
     * <p>Es su unico gate barato: el kernel no se puede probar en JUnit (necesita la GPU, el atlas y la
     * tabla), y un error de GLSL aqui deja el paso MUDO sin un solo error en el log del juego -el pipeline
     * no se crea y el `catch` lo cuenta-, que es exactamente la landmine 119.</p>
     */
    @Test
    void brickPackComputesToSpirv() {
        assumeWindows();
        compile(BRICK_PACK + ".csh", SPIRVUtils.ShaderKind.COMPUTE_SHADER);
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
    /** [DELTA] (2026-11-14) los shaders de ENTIDAD compilan con el campo y el sombreado por cara. */
    @Test
    void entityShadersCompileToSpirv() {
        assumeWindows();
        for (String ent : ENTIDADES) {
            compile(ent + ".vsh", SPIRVUtils.ShaderKind.VERTEX_SHADER);
            compile(ent + ".fsh", SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
        }
    }

    /**
     * **[DELTA] R3-particulas (2026-11-30): LA PARTICULA COMPILA CON EL CAMPO.**
     *
     * <p>`particle.vsh` ahora incluye `organellium_field.glsl` (que arrastra `organellium_ley.glsl`) y
     * declara `usampler2D Sampler6`: dos formas nuevas de romper el shader que NO se ven hasta abrir el
     * cliente. El sintoma seria peor que una particula negra: el pipeline `particle` no se crea y el
     * pase de particulas se queda mudo (landmine 119).</p>
     */
    @Test
    void particleShaderCompilesToSpirv() {
        assumeWindows();
        compile("/assets/vulkanmod/shaders/minecraft/core/particle/particle.vsh",
                SPIRVUtils.ShaderKind.VERTEX_SHADER);
        compile("/assets/vulkanmod/shaders/minecraft/core/particle/particle.fsh",
                SPIRVUtils.ShaderKind.FRAGMENT_SHADER);
    }

    /**
     * **[DELTA] MEMORIA (2026-12-10): LA SIEMBRA DEL ALBEDO COMPILA.**
     *
     * <p>Solo corre al encender la GI/rebote en caliente, asi que un error de GLSL aqui no se veria
     * hasta ese momento (y dejaria el tinte sin marca). Se compila como el resto.</p>
     */
    @Test
    void expandAlbedoComputesToSpirv() {
        assumeWindows();
        compile("/assets/vulkanmod/shaders/basic/field_expand_albedo/field_expand_albedo.csh",
                SPIRVUtils.ShaderKind.COMPUTE_SHADER);
    }

    private static void compile(String path, SPIRVUtils.ShaderKind kind) {
        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path, kind);
        assertNotNull(spirv, "sin SPIR-V: " + path);
        assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
        spirv.free();
    }
}
