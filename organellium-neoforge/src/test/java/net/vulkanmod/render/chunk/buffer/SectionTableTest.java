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
                    int slot = table.slotOf(ORIGIN_X + dx, y, ORIGIN_Z + dz);

                    assertTrue(slot >= 0 && slot < table.slots(), "slot fuera de rango: " + slot);
                    assertTrue(seen.add(slot), "slot repetido: " + slot + " en rel " + dx + "," + y + "," + dz);

                    assertEquals(slot, table.slotOf(ORIGIN_X + dx, y, ORIGIN_Z + dz));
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

        assertEquals(-1, table.slotOf(ORIGIN_X + 8, MIN_Y, ORIGIN_Z));
        assertEquals(-1, table.slotOf(ORIGIN_X - 1, MIN_Y, ORIGIN_Z));
        assertEquals(-1, table.slotOf(ORIGIN_X, MIN_Y, ORIGIN_Z + 8));
        assertEquals(-1, table.slotOf(ORIGIN_X, MIN_Y, ORIGIN_Z - 1));

        assertTrue(table.slotOf(ORIGIN_X, MIN_Y, ORIGIN_Z) >= 0);
        assertTrue(table.slotOf(ORIGIN_X + 7, MIN_Y, ORIGIN_Z + 7) >= 0);

        table.free();
    }

    @Test
    void slotIsMinusOneOutsideVerticalRange() {
        SectionTable table = table();

        assertEquals(-1, table.slotOf(ORIGIN_X, MIN_Y - 1, ORIGIN_Z));
        assertEquals(-1, table.slotOf(ORIGIN_X, MIN_Y + SECTIONS_Y, ORIGIN_Z));

        table.free();
    }

    @Test
    void registersAreIndependentPerTypeAndPerSlot() {
        SectionTable table = table();

        int a = table.slotOf(ORIGIN_X + 1, MIN_Y + 2, ORIGIN_Z + 3);
        int b = table.slotOf(ORIGIN_X + 4, MIN_Y + 7, ORIGIN_Z + 6);

        table.setIndexCount(a, 0, 111);
        table.setFirstIndex(a, 0, 222);
        table.setVertexOffset(a, 0, 333);
        table.setBaseInstance(a, 0, 444);

        table.setIndexCount(b, 1, 999);

        assertEquals(111, table.getIndexCount(a, 0));
        assertEquals(222, table.getFirstIndex(a, 0));
        assertEquals(333, table.getVertexOffset(a, 0));
        assertEquals(444, table.getBaseInstance(a, 0));

        assertEquals(999, table.getIndexCount(b, 1));
        assertEquals(0, table.getIndexCount(b, 0));
        assertEquals(0, table.getIndexCount(a, 1));

        table.free();
    }

    @Test
    void indirectCommandLivesInTheFirst16Bytes() {
        SectionTable table = table();
        int slot = table.slotOf(ORIGIN_X + 2, MIN_Y + 1, ORIGIN_Z + 2);

        table.setIndexCount(slot, 3, 6);
        table.setFirstIndex(slot, 3, 12);
        table.setVertexOffset(slot, 3, 24);
        table.setBaseInstance(slot, 3, 48);

        assertEquals(0, SectionTable.OFF_INDEX_COUNT);
        assertEquals(4, SectionTable.OFF_FIRST_INDEX);
        assertEquals(8, SectionTable.OFF_VERTEX_OFFSET);
        assertEquals(12, SectionTable.OFF_BASE_INSTANCE);
        assertEquals(32, SectionTable.STRIDE);
        assertNotEquals(0L, table.addressOf(slot, 3));

        table.free();
    }

    @Test
    void flagsComposeAndClearPerBit() {
        SectionTable table = table();
        int slot = table.slotOf(ORIGIN_X, MIN_Y, ORIGIN_Z);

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
        int slot = table.slotOf(ORIGIN_X + 5, MIN_Y + 3, ORIGIN_Z + 5);

        table.orFlags(slot, 2, SectionTable.FLAG_HAS_GEOMETRY | SectionTable.FLAG_LOD_COARSE);
        table.setLod(slot, 2, 3);
        table.setDistSq(slot, 2, 1024.5f);

        table.clearGeometry(slot, 2);

        assertEquals(0, table.getIndexCount(slot, 2));
        assertEquals(-1, table.getFirstIndex(slot, 2));
        assertEquals(-1, table.getVertexOffset(slot, 2));
        assertEquals(0, table.getFlags(slot, 2) & SectionTable.FLAG_HAS_GEOMETRY);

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