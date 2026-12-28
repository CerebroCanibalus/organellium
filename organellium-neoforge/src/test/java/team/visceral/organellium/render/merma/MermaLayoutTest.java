// [DELTA] MERMA (2026-12-23) - Module: neoforge
// Puerta del item 5: por que MERMA no mete sus vertices en el vertex buffer compartido de
// TableDraw/TAMIZ (otro formato de vertice) y que el pase equivalente existe: el kernel
// compartido `LodCulling.prepareCompact` + `vkCmdDrawIndexedIndirectCount` (lista y contador en
// VRAM, la GPU decide cuantas celdas). (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import net.vulkanmod.api.LodCulling;
import net.vulkanmod.render.vertex.CustomVertexFormat;
import org.junit.jupiter.api.Test;

class MermaLayoutTest {

    @Test
    void elFormatoDeVerticeDeMermaNoEsElCompactoDeTableDraw() {
        int merma = CustomVertexFormat.EXTERNAL_LOD_TEXTURED.getVertexSize();
        int terreno = CustomVertexFormat.COMPRESSED_TERRAIN.getVertexSize();
        System.out.printf("[merma-layout] vertice merma=%d B terreno=%d B%n", merma, terreno);
        assertTrue(merma > 0 && terreno > 0);
        assertNotEquals(merma, terreno,
                "dos formatos distintos no comparten vertex buffer: TableDraw usa el compacto");
    }

    @Test
    void laListaCompactaUsaElKernelYElPasoDeComandoCompartidos() throws Exception {
        assertEquals(20, LodCulling.INDIRECT_COMMAND_BYTES, "VkDrawIndexedIndirectCommand: 5 uints");
        assertEquals(32, LodCulling.AABB_STRIDE_BYTES, "caja del kernel: 2 vec4");
        Method compact = LodCulling.class.getMethod("prepareCompact",
                org.lwjgl.vulkan.VkCommandBuffer.class, net.vulkanmod.vulkan.memory.Buffer.class,
                long.class, net.vulkanmod.vulkan.memory.Buffer.class, long.class,
                net.vulkanmod.vulkan.memory.Buffer.class, long.class,
                net.vulkanmod.vulkan.memory.Buffer.class, long.class, int.class,
                org.joml.Matrix4f.class, int.class, int.class);
        assertTrue(compact.getReturnType() == boolean.class);
        assertTrue(LodCulling.FLAG_COMPACT == 2 && LodCulling.FLAG_OCCLUSION == 1);
    }
}
