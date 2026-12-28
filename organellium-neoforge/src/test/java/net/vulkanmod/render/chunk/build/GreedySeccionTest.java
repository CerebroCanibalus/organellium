// [DELTA] FASE A TAMIZ (2026-12-24) - Module: neoforge
//
// PUERTA DEL MESHER GREEDY DE SECCION (`GreedySeccion`):
//  - fusiona quads coplanares identicos en rectangulos <= 8x8 con las posiciones expandidas y la
//    repeticion en los bits 25..31 de UV2 (bit 25 flag, 26..28 repU-1, 29..31 repV-1);
//  - NO fusiona si cambia color, luz, plano, winding o material, ni geometria que no sea cara de
//    bloque completa; los quads no fusionados quedan BYTE A BYTE iguales;
//  - una fila de 9 se parte en 8 + 1 (tope de repeticion). (o_-)
package net.vulkanmod.render.chunk.build;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.lwjgl.system.MemoryUtil;

class GreedySeccionTest {

    private static final int V = GreedySeccion.VERTS;

    /** Escribe una cara de bloque (quad) con los 4 vertices en orden de la cara. (o_-) */
    private static void ponQuad(ByteBuffer b, int q, int[] c, int color, short luz,
                                int u0, int v0, int u1, int v1, int uv2, float[] uvs) {
        // c = 4 esquinas: 3 floats cada una (ya en bloques). (o_-)
        for (int k = 0; k < 4; k++) {
            int o = q * 80 + k * V;
            float x = c[k * 3];
            float y = c[k * 3 + 1];
            float z = c[k * 3 + 2];
            b.putShort(o + 0, (short) (x * 2048 - 8192));
            b.putShort(o + 2, (short) (y * 2048 - 8192));
            b.putShort(o + 4, (short) (z * 2048 - 8192));
            b.putShort(o + 6, luz);
            b.putInt(o + 8, color);
            int u = (uvs[k * 2] > 0.5f) ? u1 : u0;
            int v = (uvs[k * 2 + 1] > 0.5f) ? v1 : v0;
            b.putShort(o + 12, (short) u);
            b.putShort(o + 14, (short) v);
            b.putInt(o + 16, uv2);
        }
    }

    /** Cara superior (y=1) de la celda (i,j) con UV (u: x, v: z). (o_-) */
    private static void tapa(ByteBuffer b, int q, int i, int j, int color, short luz) {
        int y = 1;
        // orden: (0,0) (1,0) (1,1) (0,1) -> winding visto desde arriba. (o_-)
        int[] c = {i, y, j, i + 1, y, j, i + 1, y, j + 1, i, y, j + 1};
        float[] uvs = {0, 0, 1, 0, 1, 1, 0, 1};
        ponQuad(b, q, c, color, luz, 1000, 2000, 3000, 4000, 0x00123456, uvs);
    }

    private static ByteBuffer bufer(int quads) {
        return ByteBuffer.allocateDirect(quads * 80 + 64).order(ByteOrder.nativeOrder());
    }

    private static int reescribe(ByteBuffer b, int quads) {
        return GreedySeccion.reescribir(MemoryUtil.memAddress(b), quads * 4);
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
                tapa(b, q++, i, j, 0xFF80C040, (short) 0x0F00);
            }
        }
        int vc = reescribe(b, n);
        assertEquals(quadsOut * 4, vc, "vertexCount");
        int uv2 = b.getInt(16);
        assertTrue((uv2 & 0x02000000) != 0, "bit 25 flag greedy");
        assertEquals(repU - 1, (uv2 >> 26) & 7, "repU");
        assertEquals(repV - 1, (uv2 >> 29) & 7, "repV");
        assertEquals(0x00123456, uv2 & 0xFFFFFF, "midCoord intacto");
        // esquinas del rectangulo: x en 0..ancho, z en 0..alto. (o_-)
        int[] xs = new int[4];
        int[] zs = new int[4];
        for (int k = 0; k < 4; k++) {
            int o = k * V;
            xs[k] = (b.getShort(o) + 8192) >> 11;
            zs[k] = (b.getShort(o + 4) + 8192) >> 11;
            assertEquals(1, (b.getShort(o + 2) + 8192) >> 11, "y de la tapa");
            assertEquals((short) 0x0F00, b.getShort(o + 6), "luz");
            assertEquals(0xFF80C040, b.getInt(o + 8), "color");
            int u = b.getShort(o + 12) & 0xFFFF;
            int v = b.getShort(o + 14) & 0xFFFF;
            assertTrue(u == 1000 || u == 3000, "u de esquina del tile: " + u);
            assertTrue(v == 2000 || v == 4000, "v de esquina del tile: " + v);
        }
        assertEquals(0, Math.min(Math.min(xs[0], xs[1]), Math.min(xs[2], xs[3])));
        assertEquals(ancho, Math.max(Math.max(xs[0], xs[1]), Math.max(xs[2], xs[3])));
        assertEquals(0, Math.min(Math.min(zs[0], zs[1]), Math.min(zs[2], zs[3])));
        assertEquals(alto, Math.max(Math.max(zs[0], zs[1]), Math.max(zs[2], zs[3])));
    }

    @ParameterizedTest(name = "{0} quads en fila -> {1} quads")
    @CsvSource({
            "9, 2",   // 8 + 1 (tope de repeticion)
            "16, 2"   // 8 + 8
    })
    void parteElRectanguloLargoEnTrozosDeOcho(int n, int esperado) {
        ByteBuffer b = bufer(n);
        for (int i = 0; i < n; i++) {
            tapa(b, i, i, 0, 0xFFFFFFFF, (short) 0x0000);
        }
        assertEquals(esperado * 4, reescribe(b, n));
        int reps = 0;
        for (int q = 0; q < esperado; q++) {
            int uv2 = b.getInt(q * 80 + 16);
            if ((uv2 & 0x02000000) != 0) {
                reps += ((uv2 >> 26) & 7) + 1;
            } else {
                reps += 1;
            }
        }
        assertEquals(n, reps, "la suma de repeticiones cubre la fila");
    }

    @ParameterizedTest(name = "no fusiona: color={0} luz={1} plano={2} winding={3}")
    @CsvSource({
            "distinto, igual, igual, igual",
            "igual, distinta, igual, igual",
            "igual, igual, distinto, igual",
            "igual, igual, igual, invertido"
    })
    void noFusionaSiCambiaColorLuzPlanoOWinding(String color, String luz, String plano,
                                                String winding) {
        ByteBuffer b = bufer(2);
        tapa(b, 0, 0, 0, 0xFF808080, (short) 0x0100);
        int c2 = color.equals("distinto") ? 0xFF808081 : 0xFF808080;
        short l2 = luz.equals("distinta") ? (short) 0x0200 : (short) 0x0100;
        int y2 = plano.equals("distinto") ? 2 : 1;
        if (winding.equals("invertido")) {
            int[] c = {1, y2, 0, 1, y2, 1, 0, y2, 1, 0, y2, 0};
            float[] uvs = {0, 0, 0, 1, 1, 1, 1, 0};
            ponQuad(b, 1, c, c2, l2, 1000, 2000, 3000, 4000, 0x00123456, uvs);
        } else {
            int[] c = {1, y2, 0, 2, y2, 0, 2, y2, 1, 1, y2, 1};
            float[] uvs = {0, 0, 1, 0, 1, 1, 0, 1};
            ponQuad(b, 1, c, c2, l2, 1000, 2000, 3000, 4000, 0x00123456, uvs);
        }
        byte[] antes = new byte[160];
        b.get(0, antes);
        int vc = reescribe(b, 2);
        assertEquals(8, vc, "sin fusion");
        byte[] despues = new byte[160];
        b.get(0, despues);
        // El orden puede cambiar si el grupo no fusiona nada, pero el contenido son los mismos 2
        // quads intactos. (o_-)
        byte[][] qA = {java.util.Arrays.copyOfRange(antes, 0, 80),
                java.util.Arrays.copyOfRange(antes, 80, 160)};
        byte[][] qD = {java.util.Arrays.copyOfRange(despues, 0, 80),
                java.util.Arrays.copyOfRange(despues, 80, 160)};
        boolean igual = (java.util.Arrays.equals(qA[0], qD[0])
                && java.util.Arrays.equals(qA[1], qD[1]));
        boolean cruzado = (java.util.Arrays.equals(qA[0], qD[1])
                && java.util.Arrays.equals(qA[1], qD[0]));
        assertTrue(igual || cruzado, "quads intactos byte a byte");
    }

    @ParameterizedTest(name = "cara lateral (eje {0}) fusiona y mapea rep {1}x{2}")
    @CsvSource({
            "x, 2, 1",
            "z, 2, 1"
    })
    void laCaraVerticalTambienFusiona(String eje, int repU, int repV) {
        int n = 2;
        ByteBuffer b = bufer(n);
        for (int k = 0; k < 2; k++) {
            int[] c;
            float[] uvs;
            if (eje.equals("x")) {
                // plano x=0, z=0..1, y=0..1 (cada quad sube 1 en z). (o_-)
                int z0 = k;
                c = new int[]{0, 0, z0, 0, 0, z0 + 1, 0, 1, z0 + 1, 0, 1, z0};
                uvs = new float[]{0, 0, 1, 0, 1, 1, 0, 1};
                ponQuad(b, k, c, 0xFFAAAAAA, (short) 0, 100, 200, 300, 400, 0x0010, uvs);
            } else {
                int x0 = k;
                c = new int[]{x0, 0, 0, x0 + 1, 0, 0, x0 + 1, 1, 0, x0, 1, 0};
                uvs = new float[]{0, 0, 1, 0, 1, 1, 0, 1};
                ponQuad(b, k, c, 0xFFAAAAAA, (short) 0, 100, 200, 300, 400, 0x0010, uvs);
            }
        }
        int vc = reescribe(b, 2);
        assertEquals(4, vc, "2x1 fusionados");
        int uv2 = b.getInt(16);
        assertTrue((uv2 & 0x02000000) != 0);
        assertEquals(repU - 1, (uv2 >> 26) & 7, "repU");
        assertEquals(repV - 1, (uv2 >> 29) & 7, "repV"); // (o_-)
    }
}
