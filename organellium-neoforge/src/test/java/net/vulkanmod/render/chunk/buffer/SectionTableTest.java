// [DELTA] (2026-10-29) - Module: neoforge
package net.vulkanmod.render.chunk.buffer;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato de {@link SectionTable}: memoria off-heap pura (LWJGL), sin Vulkan, corre en cualquier JVM.
 *
 * <p><b>El caso que importa es el ORIGEN NO ALINEADO.</b> La primera version mapeaba el slot con
 * {@code x & 7}, que solo coincide con la posicion dentro del area si el origen es multiplo de 8. Con
 * un origen como 3, dos secciones distintas caian en el mismo registro y el mundo salio con sabanas
 * verdes. Por eso las constantes de aqui son a proposito NO multiplos de 8.</p>
 *
 * <p><b>Y el otro contrato es el LAYOUT:</b> los primeros 20 B del registro tienen que ser un
 * {@code VkDrawIndexedIndirectCommand} valido, en el orden de Vulkan, porque F4 va a encadenar
 * {@code vkCmdDrawIndexedIndirectCount} directamente sobre esta memoria. Eso se comprueba aqui byte a
 * byte, sin GPU. (o_o)</p>
 */
class SectionTableTest {

    private static final int ORIGIN_X = 3;
    private static final int ORIGIN_Z = -5;
    private static final int TYPES = 5;
    private static final int SECTIONS_Y = 24;
    private static final int MIN_Y = -4;

    private static SectionTable table() {
        return new SectionTable(ORIGIN_X, ORIGIN_Z, SECTIONS_Y, MIN_Y, TYPES);
    }

    @Test
    void slotIsPureAndUniqueWithinArea() {
        SectionTable table = table();

        Set<Integer> seen = new HashSet<>();

        for (int y = MIN_Y; y < MIN_Y + SECTIONS_Y; y++) {
            for (int dz = 0; dz < 8; dz++) {
                for (int dx = 0; dx < 8; dx++) {
                    int slot = table.slotOfRelative(dx, y - MIN_Y, dz);

                    assertTrue(slot >= 0 && slot < table.slots(), "slot fuera de rango: " + slot);
                    assertTrue(seen.add(slot), "slot repetido: " + slot);

                    assertEquals(slot, table.slotOfRelative(dx, y - MIN_Y, dz));
                }
            }
        }

        assertEquals(64 * SECTIONS_Y, seen.size());
        table.free();
    }

    /**
     * La prueba de la regresion: con origen 3, la seccion absoluta 11 es la relativa 8 -> FUERA del
     * area, y devolver un slot valido era exactamente el bug (11 & 7 == 3, que es una seccion real
     * del area). Ahora tiene que dar -1.
     */
    @Test
    void sectionOutsideTheAreaIsRejected() {
        SectionTable table = table();

        assertEquals(-1, table.slotOfRelative(8, 0, 0));
        assertEquals(-1, table.slotOfRelative(-1, 0, 0));
        assertEquals(-1, table.slotOfRelative(0, 0, 8));
        assertEquals(-1, table.slotOfRelative(0, 0, -1));

        assertTrue(table.slotOfRelative(0, 0, 0) >= 0);
        assertTrue(table.slotOfRelative(7, 0, 7) >= 0);

        table.free();
    }

    @Test
    void slotIsMinusOneOutsideVerticalRange() {
        SectionTable table = table();

        assertEquals(-1, table.slotOfRelative(0, -1, 0));
        assertEquals(-1, table.slotOfRelative(0, SECTIONS_Y, 0));

        table.free();
    }

    @Test
    void registersAreIndependentPerTypeAndPerSlot() {
        SectionTable table = table();

        int a = table.slotOfRelative(1, 2, 3);
        int b = table.slotOfRelative(4, 7, 6);

        table.setIndexCount(a, 0, 111);
        table.setFirstIndex(a, 0, 222);
        table.setVertexOffset(a, 0, 333);
        table.setFirstInstance(a, 0, 444);

        table.setIndexCount(b, 1, 999);

        assertEquals(111, table.getIndexCount(a, 0));
        assertEquals(222, table.getFirstIndex(a, 0));
        assertEquals(333, table.getVertexOffset(a, 0));
        assertEquals(444, table.getFirstInstance(a, 0));

        assertEquals(999, table.getIndexCount(b, 1));
        assertEquals(0, table.getIndexCount(b, 0));
        assertEquals(0, table.getIndexCount(a, 1));

        table.free();
    }

    /**
     * LO QUE F4 NECESITA: el registro, leido byte a byte, es un {@code VkDrawIndexedIndirectCommand}
     * con el orden de Vulkan — indexCount, instanceCount, firstIndex, vertexOffset, firstInstance —
     * en 0/4/8/12/16 y con el comando ocupando exactamente los primeros 20 B. Si esto cambia, el
     * {@code vkCmdDrawIndexedIndirectCount} dibuja geometria equivocada sin dar ni un error. (o_o)
     */
    @Test
    void recordIsALiteralVulkanIndirectCommand() {
        assertEquals(32, SectionTable.STRIDE);
        assertEquals(20, SectionTable.COMMAND_BYTES);

        assertEquals(0, SectionTable.OFF_INDEX_COUNT);
        assertEquals(4, SectionTable.OFF_INSTANCE_COUNT);
        assertEquals(8, SectionTable.OFF_FIRST_INDEX);
        assertEquals(12, SectionTable.OFF_VERTEX_OFFSET);
        assertEquals(16, SectionTable.OFF_FIRST_INSTANCE);

        // El comando NO puede solaparse con los metadatos.
        assertEquals(SectionTable.OFF_FIRST_INSTANCE + 4, SectionTable.OFF_FLAGS);
        assertEquals(SectionTable.OFF_FLAGS + 4, SectionTable.OFF_LOD);
        assertEquals(SectionTable.OFF_LOD + 4, SectionTable.OFF_DIST_SQ);
        assertEquals(SectionTable.OFF_DIST_SQ + 4, SectionTable.STRIDE);

        SectionTable table = table();
        int slot = table.slotOfRelative(2, 1, 3);

        // Los cinco campos del comando, escritos como los escribe el espejo.
        table.setIndexCount(slot, 0, 36);
        table.setInstanceCount(slot, 0, 1);
        table.setFirstIndex(slot, 0, 120);
        table.setVertexOffset(slot, 0, -64);
        table.setFirstInstance(slot, 0, 0);

        // Y se releen EN EL ORDEN DE VULKAN, que es lo que hara el driver.
        long address = table.addressOf(slot, 0);

        assertEquals(36, org.lwjgl.system.MemoryUtil.memGetInt(address + 0), "indexCount");
        assertEquals(1, org.lwjgl.system.MemoryUtil.memGetInt(address + 4), "instanceCount");
        assertEquals(120, org.lwjgl.system.MemoryUtil.memGetInt(address + 8), "firstIndex");
        assertEquals(-64, org.lwjgl.system.MemoryUtil.memGetInt(address + 12), "vertexOffset");
        assertEquals(0, org.lwjgl.system.MemoryUtil.memGetInt(address + 16), "firstInstance");

        table.free();
    }

    /**
     * Un registro sin geometria tiene que seguir siendo un comando LEGAL: en el comando los campos
     * son sin signo, asi que un -1 seria 0xFFFFFFFF. Con indexCount = 0 Vulkan no dibuja nada, pero
     * el cull de F4 lee el registro y no puede encontrarse basura. (o_o)
     */
    @Test
    void clearedRecordIsALegalCommandThatDrawsNothing() {
        SectionTable table = table();
        int slot = table.slotOfRelative(0, 0, 0);

        table.setIndexCount(slot, 2, 60);
        table.setInstanceCount(slot, 2, 1);
        table.setFirstIndex(slot, 2, 300);
        table.setVertexOffset(slot, 2, 900);
        table.orFlags(slot, 2, SectionTable.FLAG_HAS_GEOMETRY);

        table.clearGeometry(slot, 2);

        long address = table.addressOf(slot, 2);

        assertEquals(0, org.lwjgl.system.MemoryUtil.memGetInt(address + SectionTable.OFF_INDEX_COUNT));
        assertEquals(0, org.lwjgl.system.MemoryUtil.memGetInt(address + SectionTable.OFF_INSTANCE_COUNT));
        assertEquals(0, org.lwjgl.system.MemoryUtil.memGetInt(address + SectionTable.OFF_FIRST_INDEX));
        assertEquals(0, org.lwjgl.system.MemoryUtil.memGetInt(address + SectionTable.OFF_VERTEX_OFFSET));
        assertEquals(0, table.getFlags(slot, 2) & SectionTable.FLAG_HAS_GEOMETRY);

        table.free();
    }

    @Test
    void flagsComposeAndClearPerBit() {
        SectionTable table = table();
        int slot = table.slotOfRelative(0, 0, 0);

        table.orFlags(slot, 0, SectionTable.FLAG_HAS_GEOMETRY);
        table.orFlags(slot, 0, SectionTable.FLAG_LOD_COARSE);

        int flags = table.getFlags(slot, 0);
        assertTrue((flags & SectionTable.FLAG_HAS_GEOMETRY) != 0);
        assertTrue((flags & SectionTable.FLAG_LOD_COARSE) != 0);

        table.clearFlags(slot, 0, SectionTable.FLAG_LOD_COARSE);

        flags = table.getFlags(slot, 0);
        assertTrue((flags & SectionTable.FLAG_HAS_GEOMETRY) != 0);
        assertEquals(0, flags & SectionTable.FLAG_LOD_COARSE);

        table.free();
    }

    @Test
    void clearGeometryKeepsLodMetadata() {
        SectionTable table = table();
        int slot = table.slotOfRelative(5, 3, 5);

        table.orFlags(slot, 2, SectionTable.FLAG_HAS_GEOMETRY | SectionTable.FLAG_LOD_COARSE);
        table.setLod(slot, 2, 3);
        table.setDistSq(slot, 2, 1024.5f);

        table.clearGeometry(slot, 2);

        assertEquals(0, table.getIndexCount(slot, 2));
        assertEquals(0, table.getFirstIndex(slot, 2));
        assertEquals(0, table.getVertexOffset(slot, 2));
        assertEquals(0, table.getFlags(slot, 2) & SectionTable.FLAG_HAS_GEOMETRY);

        // El LOD sobrevive: es el contrato con el worldgen (servir malla gruesa donde ya no hay fina).
        assertTrue((table.getFlags(slot, 2) & SectionTable.FLAG_LOD_COARSE) != 0);
        assertEquals(3, table.getLod(slot, 2));
        assertEquals(1024.5f, table.getDistSq(slot, 2), 0.0001f);

        table.free();
    }

    @Test
    void sizeMatchesSlotsTimesTypesTimesStride() {
        SectionTable table = table();

        assertEquals(64 * SECTIONS_Y * TYPES * SectionTable.STRIDE, table.bytes());

        table.free();
    }

    @Test
    void rejectsNonsenseSizes() {
        assertThrows(IllegalArgumentException.class, () -> new SectionTable(0, 0, 0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new SectionTable(0, 0, 1, 0, 0));
    }
}
