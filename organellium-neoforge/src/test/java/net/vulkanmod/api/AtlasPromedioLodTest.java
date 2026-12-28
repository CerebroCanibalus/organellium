// [DELTA] MERMA (2026-12-23) - Module: neoforge
// Gates del atlas 1x1 promedio por sprite (parte pura: promedio ponderado y relleno del rect). (o_-)
package net.vulkanmod.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.nio.ByteBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class AtlasPromedioLodTest {

    @ParameterizedTest
    @CsvSource({
            "0, 0, 0, 0, 0",
            "100, 50, 25, 4, 396313",
            "255, 255, 255, 255, 65793",
            "10, 20, 30, 1, 1971210"
    })
    void elPromedioPesaPorAlfaYEmpaquetaRGBA(long sr, long sg, long sb, long peso, int esperado) {
        assertEquals(esperado, AtlasPromedioLod.promedioRgb(sr, sg, sb, peso),
                "R en byte bajo, G medio, B alto"); // (o_-)
    }

    @Test
    void elRellenoEscribeSoloElRectanguloDelSprite() {
        int w = 6;
        ByteBuffer buf = ByteBuffer.allocate(w * 4 * 4);
        int rgb = 0x16_0A_05; // R=5, G=10, B=22 (o_-)
        AtlasPromedioLod.rellenarRect(buf, w, 1, 1, 2, 2, rgb);
        assertEquals(5, buf.get((1 * w + 1) * 4) & 0xFF);
        assertEquals(10, buf.get((1 * w + 1) * 4 + 1) & 0xFF);
        assertEquals(22, buf.get((1 * w + 1) * 4 + 2) & 0xFF);
        assertEquals(0xFF, buf.get((2 * w + 2) * 4 + 3) & 0xFF);
        assertEquals(0, buf.get((0 * w + 0) * 4), "fuera del rect sigue a cero");
        assertEquals(0, buf.get((3 * w + 1) * 4), "una fila de mas queda intacta");
    }
}
