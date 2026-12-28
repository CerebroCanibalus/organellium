// [DELTA] FASE A TAMIZ (2026-12-25) - Module: neoforge
//
// PUERTA DEL GREEDY SOBRE EL VERTICE DE 16 B (`GreedySeccion16`):
//  - misma politica que el de 20 B: funde quads coplanares identicos en rectangulos <= 8x8 y
//    escribe greedy=1 + repU-1/repV-1 en los bits 114..120 de `Vertice16`;
//  - no funde si cambia color, luz, material, plano, UV, la rejilla o si ya venia fusionado;
//    los quads no fusionados quedan BYTE A BYTE iguales. (o_-)
package net.vulkanmod.render.chunk.build;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.render.chunk.Vertice16;

class GreedySeccion16Test {

    private static final int V = GreedySeccion16.VERTS;
    private static final int QD = 64;
    private static final int RGBA = 0xFF80C040;

    /** Escribe una cara de bloque (quad) en formato 16 B. (o_-) */
    private static void ponQuad(ByteBuffer b, int q, int[] c, int rgba, int block, int sky,
                                int wave, int height, int mat, boolean greedy, float u0,
                                float v0, float u1, float v1, float[] uvs) {
        for (int k = 0; k < 4; k++) {
            float u = uvs[k * 2] > 0.5f ? u1 : u0;
            float v = uvs[k * 2 + 1] > 0.5f ? v1 : v0;
            Vertice16.packTo(MemoryUtil.memAddress(b) + q * QD + k * V,
                    c[k * 3], c[k * 3 + 1], c[k * 3 + 2], block, sky, wave, height,
                    rgba, u, v, 0.5f, 0.25f, mat, greedy, 1, 1);
        }
    }

    private static final float[] UVS = {0, 0, 1, 0, 1, 1, 0, 1};

    /** Cara superior (y=1) de la celda (i,j). (o_-) */
    private static void tapa(ByteBuffer b, int q, int i, int j, int rgba, int block, int sky,
                             int mat, boolean greedy, float u0, float v0, float u1, float v1) {
        int y = 1;
        int[] c = {i, y, j, i + 1, y, j, i + 1, y, j + 1, i, y, j + 1};
        ponQuad(b, q, c, rgba, block, sky, 3, 9, mat, greedy, u0, v0, u1, v1, UVS);
    }

    private static void tapa(ByteBuffer b, int q, int i, int j, int rgba, int block, int sky,
                             int mat) {
        tapa(b, q, i, j, rgba, block, sky, mat, false, 0.25f, 0.5f, 0.5f, 0.9f);
    }

    private static ByteBuffer bufer(int quads) {
        return ByteBuffer.allocateDirect(quads * QD + 64).order(ByteOrder.LITTLE_ENDIAN);
    }

    private static int reescribe(ByteBuffer b, int quads) {
        return GreedySeccion16.reescribir(MemoryUtil.memAddress(b), quads * 4);
    }

    private static Vertice16.Decodificado lee(ByteBuffer b, int quad, int vertice) {
        int o = quad * QD + vertice * V;
        return Vertice16.unpack(new int[]{b.getInt(o), b.getInt(o + 4), b.getInt(o + 8),
                b.getInt(o + 12)});
    }

    private static void assertMismoCuadro(Vertice16.Decodificado esperado,
                                          Vertice16.Decodificado real) {
        assertEquals(esperado.blockLight(), real.blockLight(), "blockLight");
        assertEquals(esperado.skyLight(), real.skyLight(), "skyLight");
        assertEquals(esperado.waveCode(), real.waveCode(), "waveCode");
        assertEquals(esperado.heightWeight(), real.heightWeight(), "heightWeight");
        assertEquals(esperado.colorRgb(), real.colorRgb(), "colorRgb");
        assertEquals(esperado.midU(), real.midU(), 1e-6f, "midU");
        assertEquals(esperado.midV(), real.midV(), 1e-6f, "midV");
        assertEquals(esperado.materialId(), real.materialId(), "materialId");
    }

    @ParameterizedTest(name = "{0}x{1} -> {2} quads, rep {3}x{4}")
    @CsvSource({
            "2, 1, 1, 2, 1",
            "1, 2, 1, 1, 2",
            "2, 2, 1, 2, 2",
            "3, 2, 1, 3, 2",
            "8, 1, 1, 8, 1"
    })
    void fusionaElRectanguloIdenticoConRepeticion(int ancho, int alto, int quadsOut, int repU,
                                                  int repV) {
        int n = ancho * alto;
        ByteBuffer b = bufer(n);
        int q = 0;
        for (int j = 0; j < alto; j++) {
            for (int i = 0; i < ancho; i++) {
                tapa(b, q++, i, j, RGBA, 5, 12, 0);
            }
        }
        Vertice16.Decodificado ref = lee(b, 0, 0);
        float uLo = Math.round(0.25f * 4095.0f) / 4095.0f;
        float uHi = Math.round(0.5f * 4095.0f) / 4095.0f;
        float vLo = Math.round(0.5f * 4095.0f) / 4095.0f;
        float vHi = Math.round(0.9f * 4095.0f) / 4095.0f;
        int vc = reescribe(b, n);
        assertEquals(quadsOut * 4, vc, "vertexCount");
        Vertice16.Decodificado d = lee(b, 0, 0);
        assertTrue(d.greedy(), "bit greedy");
        assertEquals(repU, d.repU(), "repU");
        assertEquals(repV, d.repV(), "repV");
        assertMismoCuadro(ref, d);
        float minX = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float minZ = Float.MAX_VALUE;
        float maxZ = -Float.MAX_VALUE;
        for (int k = 0; k < 4; k++) {
            Vertice16.Decodificado c = lee(b, 0, k);
            assertEquals(1.0f, c.y(), 1e-6f, "y de la tapa");
            minX = Math.min(minX, c.x());
            maxX = Math.max(maxX, c.x());
            minZ = Math.min(minZ, c.z());
            maxZ = Math.max(maxZ, c.z());
            assertMismoCuadro(ref, c);
            assertTrue(Math.abs(c.u() - uLo) < 1e-6f || Math.abs(c.u() - uHi) < 1e-6f,
                    "u de esquina");
            assertTrue(Math.abs(c.v() - vLo) < 1e-6f || Math.abs(c.v() - vHi) < 1e-6f,
                    "v de esquina");
            assertTrue(c.greedy() && c.repU() == repU && c.repV() == repV, "rep en los 4");
        }
        assertEquals(0.0f, minX, 1e-6f);
        assertEquals((float) ancho, maxX, 1e-6f);
        assertEquals(0.0f, minZ, 1e-6f);
        assertEquals((float) alto, maxZ, 1e-6f);
    }

    @ParameterizedTest(name = "{0} quads en fila -> {1} quads, rep del 2o {2}")
    @CsvSource({
            "9, 2, 1",
            "16, 2, 8"
    })
    void parteElRectanguloLargoEnTrozosDeOcho(int n, int esperado, int repSegundo) {
        ByteBuffer b = bufer(n);
        for (int i = 0; i < n; i++) {
            tapa(b, i, i, 0, RGBA, 5, 12, 0);
        }
        assertEquals(esperado * 4, reescribe(b, n));
        assertEquals(Math.min(8, n), lee(b, 0, 0).repU());
        assertEquals(repSegundo, lee(b, 1, 0).repU());
    }

    @ParameterizedTest(name = "no fusiona: {0}")
    @CsvSource({"color", "luz", "material", "plano", "uv", "fraccion", "greedy", "solo"})
    void noFusionaSiCambiaUnSoloCampo(String caso) {
        int quads = caso.equals("solo") ? 1 : 2;
        ByteBuffer b = bufer(quads);
        tapa(b, 0, 0, 0, RGBA, 5, 12, 0);
        if (quads == 2) {
            switch (caso) {
                case "color" -> tapa(b, 1, 1, 0, 0xFF10C040, 5, 12, 0);
                case "luz" -> tapa(b, 1, 1, 0, RGBA, 6, 12, 0);
                case "material" -> tapa(b, 1, 1, 0, RGBA, 5, 12, 1);
                case "plano" -> {
                    int[] c = {1, 2, 0, 2, 2, 0, 2, 2, 1, 1, 2, 1};
                    ponQuad(b, 1, c, RGBA, 5, 12, 3, 9, 0, false, 0.25f, 0.5f, 0.5f, 0.9f, UVS);
                }
                case "uv" -> tapa(b, 1, 1, 0, RGBA, 5, 12, 0, false, 0.25f, 0.5f, 0.6f, 0.9f);
                case "fraccion" -> {
                    float[] cc = {1.5f, 1f, 0f, 2.5f, 1f, 0f, 2.5f, 1f, 1f, 1.5f, 1f, 1f};
                    ponQuadF(b, 1, cc, RGBA, 5, 12, 3, 9, 0, false, 0.25f, 0.5f, 0.5f, 0.9f);
                }
                case "greedy" -> {
                    tapa(b, 0, 0, 0, RGBA, 5, 12, 0, true, 0.25f, 0.5f, 0.5f, 0.9f);
                    tapa(b, 1, 1, 0, RGBA, 5, 12, 0, true, 0.25f, 0.5f, 0.5f, 0.9f);
                }
                default -> throw new IllegalArgumentException(caso);
            }
        }
        byte[] antes = new byte[quads * QD];
        ByteBuffer vista = b.duplicate();
        vista.clear();
        vista.get(antes);
        assertEquals(quads * 4, reescribe(b, quads), "sin fusion");
        byte[] despues = new byte[quads * QD];
        vista.clear();
        vista.get(despues);
        assertArrayEquals(antes, despues, "quads intactos byte a byte");
        if (!caso.equals("greedy")) {
            assertFalse(lee(b, 0, 0).greedy(), "sin marca greedy");
        }
    }

    private static void ponQuadF(ByteBuffer b, int q, float[] c, int rgba, int block, int sky,
                                 int wave, int height, int mat, boolean greedy, float u0,
                                 float v0, float u1, float v1) {
        for (int k = 0; k < 4; k++) {
            float u = UVS[k * 2] > 0.5f ? u1 : u0;
            float v = UVS[k * 2 + 1] > 0.5f ? v1 : v0;
            Vertice16.packTo(MemoryUtil.memAddress(b) + q * QD + k * V,
                    c[k * 3], c[k * 3 + 1], c[k * 3 + 2], block, sky, wave, height,
                    rgba, u, v, 0.5f, 0.25f, mat, greedy, 1, 1);
        }
    }

    @ParameterizedTest(name = "parcial: 1 distinto -> {0} quads")
    @CsvSource({
            "3"
    })
    void fusionaParcialCuandoUnQuadDifiere(int esperado) {
        ByteBuffer b = bufer(4);
        tapa(b, 0, 0, 0, RGBA, 5, 12, 0);
        tapa(b, 1, 1, 0, RGBA, 5, 12, 0);
        tapa(b, 2, 0, 1, RGBA, 5, 12, 0);
        tapa(b, 3, 1, 1, 0xFF10C040, 5, 12, 0);
        assertEquals(esperado * 4, reescribe(b, 4));
        Vertice16.Decodificado m = lee(b, 0, 0);
        assertTrue(m.greedy(), "el rectangulo 2x1 si se fusiona");
        assertEquals(2, m.repU(), "repU");
        assertEquals(1, m.repV(), "repV");
    }
}
