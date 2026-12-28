// [DELTA] LUMINA PERF (2026-12-21) - GATE DEL FADE EN LA TABLA (G1-bis, relevo 3 de TAMIZ).
//
// POR QUE EXISTE: con cualquier seccion desvaneciendose, el opaco caia al camino de CPU (`fadeNow
// != 0` saltaba `TableDraw`) y en el banco el fade por streaming lo dejaba fuera toda la ventana
// (`tablas=0`). Ahora el kernel calcula el alfa por tiempo desde el registro (word 6 = ms de inicio
// del fade) y reparte los dos pases. Esta puerta fija el contrato: el campo existe en la tabla, la
// CPU lo escribe al publicar y al arrancar el fade, el kernel lo lee en la MISMA word y con la
// MISMA duracion, y el kernel compila a SPIR-V. ASCII puro. (o_-)
package team.visceral.organellium.render.chunk;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.buffer.SectionTable;
import net.vulkanmod.vulkan.shader.SPIRVUtils;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class FadeEnTablaTest {

    private static final Path JAVA = Path.of("src/main/java");
    private static final Path KERNEL =
            Path.of("src/main/resources/assets/vulkanmod/shaders/basic/terrain_cull/terrain_cull.csh");

    private static String leer(Path p) throws Exception {
        assertTrue(Files.exists(p), "no existe " + p);
        return Files.readString(p, StandardCharsets.UTF_8);
    }

    /** 1) El registro guarda el inicio del fade en la word 6 del kernel y sobrevive a clearGeometry. (o_-) */
    @Test
    void elInicioDelFadeViajaEnLaWord6DelKernel() throws Exception {
        assertEquals(400, RenderSection.FADE_DURATION_MS, "duracion del fade en ms");

        // Aritmetica en 32 bits sin signo: la diferencia es correcta aunque el reloj de la vuelta. (o_-)
        long ahora = (Integer.MAX_VALUE - 100L) * 1_000_000L;
        assertEquals(400, RenderSection.aMs(ahora + 400_000_000L) - RenderSection.aMs(ahora),
                "la resta en int (mod 2^32) tiene que dar la edad en ms");

        SectionTable table = new SectionTable(0, 0, 1, 0, 5);
        int slot = table.slotOfRelative(2, 0, 3);
        assertEquals(SectionTable.OFF_LOD, SectionTable.OFF_FADE_MS, "hueco de metadatos word 6");
        assertEquals(24, SectionTable.OFF_FADE_MS, "byte 24 = word 6 en el kernel");

        table.setFadeStartMs(slot, 1, 123456);
        table.setIndexCount(slot, 1, 60);
        table.setFadeStartMs(slot, 1, 123456);
        table.clearGeometry(slot, 1);
        assertEquals(123456, table.getFadeStartMs(slot, 1), "clearGeometry conserva el fade");
        table.free();

        String kernel = leer(KERNEL);
        assertTrue(kernel.contains("records[recBase + 6u]"), "el kernel lee el inicio en la word 6");
        assertTrue(kernel.contains("cull.z - records[recBase + 6u]"), "edad por resta unsigned");
        assertTrue(kernel.contains("const uint CULL_FADE = 8u;"), "banderas del push");
        assertTrue(kernel.contains("const uint FADE_MS = 400u;"), "duracion en el kernel");
        assertTrue(kernel.contains("firstInstance |= fadeAlpha << 24;"), "alfa en el byte alto");
        assertTrue(kernel.contains("atomicAdd(counts[fadeCountIndex], 1u)")
                        && kernel.contains("lote.x * CMD_UINTS"), "lista de fade GLOBAL contigua");

        String render = leer(JAVA.resolve("net/vulkanmod/render/chunk/RenderSection.java"));
        assertTrue(render.contains("table.setFadeStartMs(slot, type, ms)"), "markFadeStart escribe la tabla");
        assertTrue(render.contains("table.setFadeStartMs(slot, type, fadeStartMs())"),
                "publishDrawParameters escribe el fade");
        String draw = leer(JAVA.resolve("team/visceral/organellium/render/chunk/TableDraw.java"));
        assertTrue(draw.contains("CULL_FADE"), "TableDraw pasa las banderas");
        assertTrue(draw.contains("push.putInt(88, fadeNowMs)"), "cull.z lleva el reloj de fade");
        assertTrue(draw.contains("reservar(ChunkArea area, TerrainRenderType renderType, long fadeNow"),
                "el lote de tabla acepta fadeNow");
        assertTrue(draw.contains("dibujarFade(cb, i)") || draw.contains("dibujarFade("), "draw del pase de fade");
        String world = leer(JAVA.resolve("net/vulkanmod/render/chunk/WorldRenderer.java"));
        assertTrue(world.contains("TableDraw.reservar") && world.contains("TableDraw.despacharLote"),
                "WorldRenderer graba el lote de tabla");
        assertTrue(world.contains("tieneFade(fadeNowParam)"), "fadePending sale del area con fade vivo");
        assertTrue(world.contains("TableDraw.loteHayFade") && world.contains("TableDraw.dibujarFade"),
                "el lote separa el pase de fade");
        String buffers = leer(JAVA.resolve("net/vulkanmod/render/chunk/buffer/DrawBuffers.java"));
        assertTrue(buffers.contains("TableDraw.draw(") == false, "la tabla ya no se llama por area");
    }

    /** 2) El kernel de la tabla compila a SPIR-V con el fade dentro (shaderc de runtime). (o_-) */
    @Test
    void elKernelDeTablaCompilaASpirv() throws Exception {
        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
        assertNotNull(leer(KERNEL));

        SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(
                "/assets/vulkanmod/shaders/basic/terrain_cull/terrain_cull.csh",
                SPIRVUtils.ShaderKind.COMPUTE_SHADER);
        assertNotNull(spirv, "sin SPIR-V: terrain_cull.csh");
        assertNotNull(spirv.bytecode(), "bytecode nulo");
        assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio");
        spirv.free();
    }

    /** 3) La lista de slots visibles del grafo (cola del area) alimenta el dispatch del kernel. (o_-) */
    @Test
    void laListaDeVisiblesDelGrafoAlimentaAlKernel() throws Exception {
        String kernel = leer(KERNEL);
        assertTrue(kernel.contains("uint entry = vis[lote.y + inv];"), "el kernel lee la entrada global");
        assertTrue(kernel.contains("inv >= lote.x"), "el dispatch se acota a los visibles");
        assertTrue(kernel.contains("uint slot = entry & 0xFFFFu;"), "entrada = area<<16 | slot");
        assertTrue(kernel.contains("uint area = entry >> 16u;"), "area de la entrada");
        assertTrue(kernel.contains("layout (std430, binding = 5) readonly buffer VisData"),
                "binding 5 de la lista");
        assertTrue(kernel.contains("layout (std430, binding = 6) readonly buffer AreaMeta"),
                "binding 6 de la metadata de area");

        String draw = leer(JAVA.resolve("team/visceral/organellium/render/chunk/TableDraw.java"));
        assertTrue(draw.contains("public static int marcarVisibles(ChunkArea area)"),
                "TableDraw arma la lista desde la cola del area");
        assertTrue(draw.contains("(area.index << 16) | (slot & 0xFFFF)"),
                "escribe entrada global area<<16 | slot");
        assertTrue(draw.contains("MemoryUtil.memPutInt(loteVisAddr"),
                "escribe la lista global por direccion directa");
        assertTrue(draw.contains("MemoryUtil.memPutInt(loteMetaAddr + ((long) (mb + META_ORIGEN_X) << 2)"),
                "la metadata de area lleva su origen relativo");
        assertTrue(!draw.contains("META_VIS"),
                "la metadata ya no lleva visibles: los contadores son globales");
        assertTrue(draw.contains("new ComputePipeline.BufferResource(tablaGlobal.getId()"),
                "el dispatch lee la tabla global");
        assertTrue(draw.contains("(area.index << 16) | (slot & 0xFFFF)"),
                "la lista global empaqueta area y slot");
        assertTrue(draw.contains("pipeline.dispatch(commandBuffer, (totalVisible + WORKGROUP - 1) / WORKGROUP"),
                "UN dispatch: grupos = ceil(totalVisible/64)");

        String world = leer(JAVA.resolve("net/vulkanmod/render/chunk/WorldRenderer.java"));
        assertTrue(world.contains("TableDraw.marcarVisibles(chunkArea)"), "WorldRenderer marca visibles");
        assertTrue(world.contains("TableDraw.reservar(chunkArea, terrainRenderType, fadeNowParam, visibles)"),
                "un item por area con el numero de visibles");
    }

    /**
     * 4) TAMIZ T3: UN vertex buffer por tipo, seccion absoluta modulo 256 en `baseInstance`, camara
     * modulo 4096 en ChunkOffset y UN draw indirecto por pase (main y fade). (o_-)
     */
    @Test
    void elVertexBufferEsUnoYElPaseGastaUnDraw() throws Exception {
        String buffers = leer(JAVA.resolve("net/vulkanmod/render/chunk/buffer/DrawBuffers.java"));
        assertTrue(buffers.contains("SHARED_VERTEX") && buffers.contains("bindSharedVertex"),
                "vertex buffer compartido por tipo y atado unico por pase");
        assertTrue(buffers.contains("final int xSec = (xOffset >> 4) & 255;")
                        && buffers.contains("final int ySec = (yOffset >> 4) & 255;"),
                "baseInstance = indice de seccion absoluto modulo 256");
        assertTrue(buffers.contains("camMod(camX)") && buffers.contains("Math.floor(cam / 4096.0)"),
                "ChunkOffset = camara modulo 4096");
        assertTrue(buffers.contains("DrawBuffers.releaseSharedBuffers") || buffers.contains("releaseSharedBuffers"),
                "los compartidos se sueltan al descargar el mundo");

        String kernel = leer(KERNEL);
        assertTrue(kernel.contains("uint outBaseUint = bases.y;")
                        && kernel.contains("uint mainCountIndex = bases.z & 0xFFFFu;")
                        && kernel.contains("uint fadeCountIndex = bases.z >> 16u;"),
                "salida y contadores globales en el push");
        assertTrue(kernel.contains("atomicAdd(counts[mainCountIndex], 1u);")
                        && kernel.contains("atomicAdd(counts[fadeCountIndex], 1u);"),
                "contadores globales main/fade");

        String draw = leer(JAVA.resolve("team/visceral/organellium/render/chunk/TableDraw.java"));
        assertTrue(draw.contains("public static void dibujar(VkCommandBuffer commandBuffer)")
                        && draw.contains("public static void dibujarFade(VkCommandBuffer commandBuffer)"),
                "un draw por pase sin indice de item");
        assertTrue(draw.contains("loteOut.reserve((int) bytes)")
                        && draw.contains("loteMainCount = mainCount;")
                        && draw.contains("loteFadeCount = fadeCount;"),
                "una salida y dos contadores por pasada");

        String world = leer(JAVA.resolve("net/vulkanmod/render/chunk/WorldRenderer.java"));
        assertTrue(world.contains("TableDraw.dibujar(cb);") && world.contains("TableDraw.dibujarFade(cb);"),
                "WorldRenderer graba un draw por pase");
        assertTrue(world.contains("DrawBuffers.bindSharedVertex(cb, pipeline, terrainRenderType")
                        && world.contains("DrawBuffers.bindSharedVertex(cb, fadePipeline, terrainRenderType"),
                "atado unico del vertex buffer compartido");
        assertTrue(!world.contains("TableDraw.dibujar(cb, i)") && !world.contains("TableDraw.dibujarFade(cb, i)"),
                "no queda draw por area");

        String formula = "vec3 relSec = mod(baseOffset * 16.0 - ChunkOffset + 2048.0, 4096.0) - 2048.0;";
        String[] shaders = {
                "basic/terrain/terrain.vsh",
                "basic/terrain/terrain_fade.vsh",
                "basic/shadow_terrain/shadow_terrain.vsh",
                "basic/radiance_material/radiance_material.vsh",
                "sodium/block_shim.vsh"
        };
        for (String sh : shaders) {
            String text = leer(Path.of("src/main/resources/assets/vulkanmod/shaders").resolve(sh));
            assertTrue(text.contains(formula) && text.contains("relSec + 4.0"),
                    sh + ": tiene que usar la seccion global modulo 4096");
        }

        Assumptions.assumeTrue(
                System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win"),
                "natives de shaderc solo en Windows (contrato .bat del repo)");
        for (String path : new String[]{
                "/assets/vulkanmod/shaders/basic/shadow_terrain/shadow_terrain.vsh",
                "/assets/vulkanmod/shaders/basic/radiance_material/radiance_material.vsh"}) {
            SPIRVUtils.SPIRV spirv = SPIRVUtils.compileShaderAbsoluteFile(path,
                    SPIRVUtils.ShaderKind.VERTEX_SHADER);
            assertNotNull(spirv, "sin SPIR-V: " + path);
            assertNotNull(spirv.bytecode(), "bytecode nulo: " + path);
            assertTrue(spirv.bytecode().remaining() > 0, "SPIR-V vacio: " + path);
            spirv.free();
        }
    }
}
