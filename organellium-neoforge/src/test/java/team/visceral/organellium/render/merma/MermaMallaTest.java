// [DELTA] MERMA F1 (2026-12-22) - Module: neoforge
//
// Puerta aislada (sin cliente) de la malla CUBICA a paso s: cada sub-celda es una tapa horizontal
// plana; donde el vecino es mas bajo se emite una pared vertical (riser). Se comprueba que:
//   - un terreno plano colapsa con greedy (1 tapa + 8 quads de faldon) y todas las quads son
//     horizontales o verticales (nunca rampas inclinadas)
//   - un escalon de 1 bloque produce una pared vertical de 64 a 65 en el plano esperado
//   - arboles, copas e hielo anaden geometria valida y los indices quedan en rango
//   - subir el paso reduce quads por chunk y el formato (40 B/vertice, 6 indices/quad) se respeta.
// (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaMallaTest {

    private static final MermaPaleta PAL = new MermaPaleta();
    private static final int VERT = MermaMalla.VERT_BYTES;

    private static int[] topesOndulados(int n, int paso) {
        int m = n + 1;
        int[] topes = new int[m * m];
        for (int j = 0; j < m; j++) {
            for (int i = 0; i < m; i++) {
                double x = i * paso;
                double z = j * paso;
                topes[i + m * j] = 64 + (int) Math.round(8.0 * Math.sin(x * 0.13)
                        + 5.0 * Math.cos(z * 0.17));
            }
        }
        return topes;
    }

    private static float[] posQuad(FloatBuffer fb, int q, int c) {
        int base = (q * 4 + c) * 10;
        return new float[]{fb.get(base), fb.get(base + 1), fb.get(base + 2)}; // (o_-)
    }

    /** Ninguna quad puede ser rampa: o plana (4 Y iguales) o vertical (X o Z constante). (o_-) */
    private static void comprobarCubos(byte[] vbuf) {
        assertEquals(0, vbuf.length % VERT, "los vertices son multiplos de 40 B");
        int nv = vbuf.length / VERT;
        FloatBuffer fb = ByteBuffer.wrap(vbuf).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        for (int q = 0; q * 4 + 3 < nv; q++) {
            float[][] p = new float[4][];
            for (int c = 0; c < 4; c++) {
                p[c] = posQuad(fb, q, c);
            }
            boolean horizontal = p[0][1] == p[1][1] && p[1][1] == p[2][1] && p[2][1] == p[3][1];
            if (horizontal) {
                continue;
            }
            boolean xConst = p[0][0] == p[1][0] && p[1][0] == p[2][0] && p[2][0] == p[3][0];
            boolean zConst = p[0][2] == p[1][2] && p[1][2] == p[2][2] && p[2][2] == p[3][2];
            // [DELTA] MERMA (2026-12-23): cara de COPA con techo estrechado: base y techo
            // horizontales (trapecio), no una rampa del terreno. (o_-)
            boolean copaTrapecio = p[0][1] == p[1][1] && p[2][1] == p[3][1] && p[2][1] > p[0][1];
            assertTrue(xConst || zConst || copaTrapecio,
                    "quad no cubica (rampa inclinada) en quad " + q);
        }
    }

    private static boolean hayPared(byte[] vbuf, float xEsp, float yBaja, float yAlta) {
        int nv = vbuf.length / VERT;
        FloatBuffer fb = ByteBuffer.wrap(vbuf).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        for (int q = 0; q * 4 + 3 < nv; q++) {
            float[][] p = new float[4][];
            boolean xOk = true;
            float minY = Float.MAX_VALUE;
            float maxY = -Float.MAX_VALUE;
            for (int c = 0; c < 4; c++) {
                p[c] = posQuad(fb, q, c);
                if (p[c][0] != xEsp) {
                    xOk = false;
                }
                minY = Math.min(minY, p[c][1]);
                maxY = Math.max(maxY, p[c][1]);
            }
            if (xOk && minY == yBaja && maxY == yAlta) {
                return true;
            }
        }
        return false;
    }

    private static boolean hayTapa(byte[] vbuf, float yEsp) {
        int nv = vbuf.length / VERT;
        FloatBuffer fb = ByteBuffer.wrap(vbuf).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
        for (int q = 0; q * 4 + 3 < nv; q++) {
            boolean ok = true;
            for (int c = 0; c < 4; c++) {
                if (posQuad(fb, q, c)[1] != yEsp) {
                    ok = false;
                    break;
                }
            }
            if (ok) {
                return true;
            }
        }
        return false;
    }

    @Test
    void unTerrenoPlanoSeColapsaYUnEscalonEsCubico() {
        int n = 8;
        int m = n + 1;
        int[] topes = new int[m * m];
        java.util.Arrays.fill(topes, 64);
        byte[] tipo = new byte[n * n];
        int[] tinte = new int[n * n];
        java.util.Arrays.fill(tinte, 0x80C040);
        int[] tinteAgua = new int[n * n];
        MermaMalla.Resultado r = MermaMalla.construir(0, 0, 2, n, topes, tipo, tinte, tinteAgua,
                63, PAL);
        assertEquals(9, r.quadsOpaque(), "plano: 1 tapa greedy + 8 quads de faldon");
        assertEquals(0, r.quadsAgua(), "sin celdas bajo el mar no hay agua");
        assertEquals(r.quadsOpaque() * 4, r.nvOpaque(), "un quad = 4 vertices");
        assertEquals(r.quadsOpaque() * 6, r.niOpaque(), "un quad = 6 indices");
        assertEquals(VERT * 4 * r.quadsOpaque(), r.vOpaque().length, "40 B por vertice");
        comprobarCubos(r.vOpaque());

        // Escalon de 1 bloque en x=12 (paso 4, sub-celda de 4 bloques): pared vertical. (o_-)
        int[] escalon = new int[m * m];
        for (int j = 0; j < m; j++) {
            for (int i = 0; i < m; i++) {
                escalon[i + m * j] = i >= 4 ? 65 : 64;
            }
        }
        MermaMalla.Resultado e = MermaMalla.construir(0, 0, 4, n, escalon, tipo, tinte,
                tinteAgua, 63, PAL);
        comprobarCubos(e.vOpaque());
        assertTrue(hayTapa(e.vOpaque(), 64.0f), "debe haber tapa horizontal a y=64");
        assertTrue(hayTapa(e.vOpaque(), 65.0f), "debe haber tapa horizontal a y=65");
        assertTrue(hayPared(e.vOpaque(), 12.0f, 64.0f, 65.0f),
                "el escalon debe ser una pared vertical de 64 a 65 en x=12");
    }

    @ParameterizedTest
    @CsvSource({"arbol, 23", "copa, 14", "hielo, 9"})
    void lasPiezasNuevasAnadenGeometriaValida(String pieza, int quadsEsperados) {
        int n = 8;
        int m = n + 1;
        int[] topes = new int[m * m];
        java.util.Arrays.fill(topes, 40);
        byte[] tipo = new byte[n * n];
        int[] tinte = new int[n * n];
        java.util.Arrays.fill(tinte, 0x80C040);
        int[] tinteAgua = new int[n * n];
        byte[] agua = null;
        int[] arboles = null;
        int[] copas = null;
        if ("arbol".equals(pieza)) {
            arboles = new int[]{4, 4, 40, MermaPaleta.ARBOL_ROBLE | (5 << 8), 0x80C040};
        } else if ("copa".equals(pieza)) {
            copas = new int[]{2, 2, MermaPaleta.ARBOL_ROBLE | (4 << 8), 0x80C040};
        } else {
            agua = new byte[n * n];
            java.util.Arrays.fill(agua, (byte) 2);
            java.util.Arrays.fill(tinteAgua, 0xCFE8FF);
        }
        MermaMalla.Resultado r = MermaMalla.construir(0, 0, 2, n, topes, tipo, tinte, tinteAgua,
                agua, arboles, copas, 63, PAL);
        assertEquals(quadsEsperados, r.quadsOpaque(), "quads opacas de " + pieza);
        assertEquals(0, r.quadsAgua(), "hielo/arbol/copa no van al pase de agua");
        assertEquals(0, r.vOpaque().length % VERT);
        assertEquals(r.quadsOpaque() * 4, r.nvOpaque());
        comprobarCubos(r.vOpaque());
        int nv = r.vOpaque().length / VERT;
        java.nio.IntBuffer ib = ByteBuffer.wrap(r.iOpaque())
                .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int i = 0; i < ib.limit(); i++) {
            int idx = ib.get(i);
            assertTrue(idx >= 0 && idx < nv, pieza + ": indice fuera de rango " + idx);
        }
        if ("copa".equals(pieza)) {
            // [DELTA] MERMA (2026-12-23): la copa tiene techo MAS ESTRECHO que la base. (o_-)
            FloatBuffer fb = ByteBuffer.wrap(r.vOpaque()).order(ByteOrder.LITTLE_ENDIAN)
                    .asFloatBuffer();
            boolean afinada = false;
            for (int q = 0; q * 4 + 3 < nv && !afinada; q++) {
                float[][] p = new float[4][];
                for (int c = 0; c < 4; c++) {
                    p[c] = posQuad(fb, q, c);
                }
                boolean baseTop = p[0][1] == p[1][1] && p[2][1] == p[3][1] && p[2][1] > p[0][1];
                if (!baseTop) {
                    continue;
                }
                float anchoBase = Math.abs(p[1][0] - p[0][0]) + Math.abs(p[1][2] - p[0][2]);
                float anchoTecho = Math.abs(p[3][0] - p[2][0]) + Math.abs(p[3][2] - p[2][2]);
                if (anchoTecho < anchoBase - 0.01f) {
                    afinada = true;
                }
            }
            assertTrue(afinada, "la copa debe estrecharse hacia el techo");
        }
    }

    @Test
    void elAguaBajoElMarSeFusionaEnUnPlano() {
        int n = 8;
        int m = n + 1;
        int[] topes = new int[m * m];
        java.util.Arrays.fill(topes, 40); // todo bajo el mar (o_-)
        byte[] tipo = new byte[n * n];
        int[] tinte = new int[n * n];
        int[] tinteAgua = new int[n * n];
        java.util.Arrays.fill(tinteAgua, 0x3F76E4);
        MermaMalla.Resultado r = MermaMalla.construir(0, 0, 4, n, topes, tipo, tinte, tinteAgua,
                63, PAL);
        assertEquals(1, r.quadsAgua(), "agua plana debe colapsar a 1 quad greedy");
        assertEquals(4, r.nvAgua());
        assertEquals(6, r.niAgua());
        comprobarCubos(r.vAgua());
    }

    @ParameterizedTest
    @CsvSource({"2", "4", "8", "16", "32", "64", "128"})
    void laMallaDegradadaBajaQuadsConElPaso(int paso) {
        int n = Merma.LADO / paso;
        int m = n + 1;
        int[] topes = topesOndulados(n, paso);
        byte[] tipo = new byte[n * n];
        int[] tinte = new int[n * n];
        int[] tinteAgua = new int[n * n];
        java.util.Arrays.fill(tinte, 0x80C040);
        MermaMalla.Resultado r = MermaMalla.construir(256, -128, paso, n, topes, tipo, tinte,
                tinteAgua, 63, PAL);
        assertTrue(r.quadsOpaque() > 0, "la malla no puede ser vacia en paso=" + paso);
        assertEquals(0, r.vOpaque().length % VERT);
        assertEquals(0, r.niOpaque() % 6, "los indices son triangulos");
        int nv = r.vOpaque().length / VERT;
        assertEquals(r.quadsOpaque() * 4, nv, "un quad = 4 vertices");
        comprobarCubos(r.vOpaque());
        java.nio.IntBuffer ib = ByteBuffer.wrap(r.iOpaque())
                .order(ByteOrder.LITTLE_ENDIAN).asIntBuffer();
        for (int i = 0; i < ib.limit(); i++) {
            int idx = ib.get(i);
            assertTrue(idx >= 0 && idx < nv, "indice fuera de rango: " + idx + " / " + nv);
        }
        long qChunk = Math.round(r.quadsOpaque() / 16.0);
        System.out.printf("[merma-cubo] paso=%d n=%d quads_tile=%d quads_chunk=%d%n",
                paso, n, r.quadsOpaque(), qChunk);
        assertTrue(qChunk <= 800, "el paso grueso no deberia pasar de 800 quads/chunk");
    }
}
