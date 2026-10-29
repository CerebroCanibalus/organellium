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
 * Contrato de {@link SectionTable}: es memoria off-heap pura (LWJGL), no toca Vulkan, asi que corre
 * en cualquier JVM. Lo que se prueba es lo que puede romper el cull y el LOD mas adelante:
 * que el slot sea una FUNCION PURA y unica, que el layout sea el que dice ser, y que las banderas
 * se puedan componer sin pisarse.
 */
class SectionTableTest {

    private static final int TYPES = 5;
    private static final int SECTIONS_Y = 24;
    private static final int MIN_Y = -4;

    @Test
    void slotIsPureAndUniqueWithinArea() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);

        Set<Integer> seen = new HashSet<>();

        for (int y = MIN_Y; y < MIN_Y + SECTIONS_Y; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    int slot = table.slotOf(x, y, z);

                    assertTrue(slot >= 0 && slot < table.slots(), "slot fuera de rango: " + slot);
                    assertTrue(seen.add(slot), "slot repetido: " + slot + " en " + x + "," + y + "," + z);

                    // PURA: la misma coordenada da el mismo slot, siempre.
                    assertEquals(slot, table.slotOf(x, y, z));
                }
            }
        }

        assertEquals(64 * SECTIONS_Y, seen.size(), "no se cubrieron todos los slots del area");
    }

    @Test
    void slotIgnoresAreaHighBitsSoAMovedSectionReusesItsSlot() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);

        // Un area son 8x8 secciones: la seccion 8 de la 0 es la 0 de la siguiente. El slot solo mira
        // los 3 bits bajos, que es lo que hace que reasignar sea gratis. (o_o)
        assertEquals(table.slotOf(0, MIN_Y, 0), table.slotOf(8, MIN_Y, 0));
        assertEquals(table.slotOf(3, MIN_Y, 5), table.slotOf(19, MIN_Y, 13));
    }

    @Test
    void slotIsMinusOneOutsideVerticalRange() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);

        assertEquals(-1, table.slotOf(0, MIN_Y - 1, 0));
        assertEquals(-1, table.slotOf(0, MIN_Y + SECTIONS_Y, 0));
    }

    @Test
    void registersAreIndependentPerTypeAndPerSlot() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);

        int a = table.slotOf(1, MIN_Y + 2, 3);
        int b = table.slotOf(4, MIN_Y + 7, 6);

        table.setIndexCount(a, 0, 111);
        table.setFirstIndex(a, 0, 222);
        table.setVertexOffset(a, 0, 333);
        table.setBaseInstance(a, 0, 444);

        table.setIndexCount(b, 1, 999);

        assertEquals(111, table.getIndexCount(a, 0));
        assertEquals(222, table.getFirstIndex(a, 0));
        assertEquals(333, table.getVertexOffset(a, 0));
        assertEquals(444, table.getBaseInstance(a, 0));

        // Ni otro slot ni otro tipo lo pisan.
        assertEquals(999, table.getIndexCount(b, 1));
        assertEquals(0, table.getIndexCount(b, 0));
        assertEquals(0, table.getIndexCount(a, 1));

        table.free();
    }

    @Test
    void indirectCommandLivesInTheFirst16Bytes() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);
        int slot = table.slotOf(2, MIN_Y + 1, 2);

        table.setIndexCount(slot, 3, 6);
        table.setFirstIndex(slot, 3, 12);
        table.setVertexOffset(slot, 3, 24);
        table.setBaseInstance(slot, 3, 48);

        // El contrato con vkCmdDrawIndexedIndirect: campos a 0,4,8,12 y stride 32. (^-^)
        long base = table.addressOf(slot, 3);
        assertEquals(0, SectionTable.OFF_INDEX_COUNT);
        assertEquals(4, SectionTable.OFF_FIRST_INDEX);
        assertEquals(8, SectionTable.OFF_VERTEX_OFFSET);
        assertEquals(12, SectionTable.OFF_BASE_INSTANCE);
        assertEquals(32, SectionTable.STRIDE);
        assertNotEquals(0L, base);

        table.free();
    }

    @Test
    void flagsComposeAndClearPerBit() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);
        int slot = table.slotOf(0, MIN_Y, 0);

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
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);
        int slot = table.slotOf(5, MIN_Y + 3, 5);

        table.orFlags(slot, 2, SectionTable.FLAG_HAS_GEOMETRY | SectionTable.FLAG_LOD_COARSE);
        table.setLod(slot, 2, 3);
        table.setDistSq(slot, 2, 1024.5f);

        table.clearGeometry(slot, 2);

        assertEquals(0, table.getIndexCount(slot, 2));
        assertEquals(-1, table.getFirstIndex(slot, 2));
        assertEquals(-1, table.getVertexOffset(slot, 2));
        assertEquals(0, table.getFlags(slot, 2) & SectionTable.FLAG_HAS_GEOMETRY);

        // El LOD sobrevive: quien libera geometria no decide el LOD. (o_o)
        assertTrue((table.getFlags(slot, 2) & SectionTable.FLAG_LOD_COARSE) != 0);
        assertEquals(3, table.getLod(slot, 2));
        assertEquals(1024.5f, table.getDistSq(slot, 2), 0.0001f);

        table.free();
    }

    @Test
    void sizeMatchesSlotsTimesTypesTimesStride() {
        SectionTable table = new SectionTable(SECTIONS_Y, MIN_Y, TYPES);

        assertEquals(64 * SECTIONS_Y * TYPES * SectionTable.STRIDE, table.bytes());

        table.free();
    }

    @Test
    void rejectsNonsenseSizes() {
        assertThrows(IllegalArgumentException.class, () -> new SectionTable(0, 0, 1));
        assertThrows(IllegalArgumentException.class, () -> new SectionTable(1, 0, 0));
    }
}