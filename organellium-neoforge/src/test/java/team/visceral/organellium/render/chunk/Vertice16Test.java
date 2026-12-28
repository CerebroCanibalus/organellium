// [DELTA] TAMIZ T3 VERTICE16 (2026-12-25) - Module: neoforge
package team.visceral.organellium.render.chunk;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): contrato de bits y errores de cuantizacion del
 * vertice de 16 B (`Vertice16`). 16 B fijos (4 uints) frente a los 20 B actuales = -20 % de arena.
 */
class Vertice16Test {

    @ParameterizedTest(name = "pos=({0},{1},{2}) uv=({3},{4}) mid=({5},{6})")
    @CsvSource({
            "0.0,   0.0,  0.0,  0.0,    0.0,    0.0,    0.0",
            "16.0, 16.0, 16.0,  1.0,    1.0,    1.0,    1.0",
            "15.5,  0.875, 3.25, 0.4375, 0.8125, 0.5, 0.5",
            "1.0078125, 7.333, 12.111, 0.1234, 0.9876, 0.3333, 0.6667"
    })
    void redondeaDentroDeLaTolerancia(float x, float y, float z, float u, float v, float mu, float mv) {
        int[] out = new int[4];
        Vertice16.pack(out, x, y, z, 7, 13, 5, 9, 0xFF80C040, u, v, mu, mv, 1, true, 3, 5);

        Vertice16.Decodificado d = Vertice16.unpack(out);

        assertEquals(Vertice16.BYTES, out.length * 4, "16 B = 4 uints");
        assertTrue(Math.abs(d.x() - x) <= 1.0f / (2 * Vertice16.POS_MUL) + 1e-4, "x");
        assertTrue(Math.abs(d.y() - y) <= 1.0f / (2 * Vertice16.POS_MUL) + 1e-4, "y");
        assertTrue(Math.abs(d.z() - z) <= 1.0f / (2 * Vertice16.POS_MUL) + 1e-4, "z");
        assertTrue(Math.abs(d.u() - u) <= 1.0f / (2 * Vertice16.UV_MUL) + 1e-4, "u");
        assertTrue(Math.abs(d.v() - v) <= 1.0f / (2 * Vertice16.UV_MUL) + 1e-4, "v");
        assertTrue(Math.abs(d.midU() - mu) <= 1.0f / (2 * Vertice16.MID_MUL) + 1e-4, "midU");
        assertTrue(Math.abs(d.midV() - mv) <= 1.0f / (2 * Vertice16.MID_MUL) + 1e-4, "midV");

        assertEquals(7, d.blockLight());
        assertEquals(13, d.skyLight());
        assertEquals(5, d.waveCode());
        assertEquals(9, d.heightWeight());
        assertEquals(1, d.materialId());
        assertTrue(d.greedy());
        assertEquals(3, d.repU());
        assertEquals(5, d.repV());
        assertEquals(255, d.alpha(), "alpha del vertice de terreno = 1.0");
    }

    @Test
    void colorRgb565YReservados() {
        int[] out = new int[4];
        Vertice16.pack(out, 1f, 2f, 3f, 0, 15, 0, 0, 0xFF808080, 0f, 0f, 0f, 0f, 0, false, 1, 1);
        Vertice16.Decodificado d = Vertice16.unpack(out);

        assertTrue(Math.abs(((d.colorRgb() >> 16) & 0xFF) - 0x80) <= 5, "R5: +-5");
        assertTrue(Math.abs(((d.colorRgb() >> 8) & 0xFF) - 0x80) <= 3, "G6: +-3");
        assertTrue(Math.abs((d.colorRgb() & 0xFF) - 0x80) <= 5, "B5: +-5");
        assertEquals(0, d.materialId());
        assertEquals(1, d.repU(), "normal = rep 1");
        assertEquals(1, d.repV());
        assertEquals(0, out[3] >>> 25, "7 bits reservados a cero (121..127)");
    }
}
