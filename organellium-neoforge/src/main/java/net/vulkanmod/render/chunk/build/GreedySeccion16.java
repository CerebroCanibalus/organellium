// [DELTA] FASE A TAMIZ (2026-12-25) - Module: neoforge
//
// GREEDY DE SECCION SOBRE EL VERTICE DE 16 B (`Vertice16`).
//
// Misma politica que `GreedySeccion` (20 B): se funden quads coplanares IDENTICOS en
// rectangulos <= 8x8 y los quads no fusionados quedan BYTE A BYTE iguales. Comparte la
// validacion de geometria y el empaquetado de rectangulos de `GreedySeccion`; aqui solo cambia
// la lectura/escritura de los 4 uints: posicion 12+12+12 bits a 1/128 de bloque, luz/ola/altura
// en 16 bits, color RGB565, UV0 12+12, mid 10+10, material 2, greedy 1 + repU-1 3 + repV-1 3
// (bits 114..120, los mismos que leen los shaders en la palabra `packed`). (o_-)
package net.vulkanmod.render.chunk.build;

import java.util.ArrayList;
import java.util.HashMap;

public final class GreedySeccion16 {

    public static final int VERTS = 16;
    private static final int VERTS_QUAD = 64;
    private static final int MAX_REP = GreedySeccion.MAX_REP;

    private GreedySeccion16() {
    }

    /**
     * Reescribe en sitio el buffer de vertices de 16 B `base` (quads = vertexCount/4).
     * Devuelve el nuevo vertexCount (<= el de entrada). (o_-)
     */
    public static int reescribir(long base, int vertexCount) {
        if (vertexCount < 8 || (vertexCount & 3) != 0) {
            return vertexCount;
        }
        int quads = vertexCount / 4;
        byte[] src = new byte[quads * VERTS_QUAD];
        org.lwjgl.system.MemoryUtil.memByteBuffer(base, src.length).get(src);

        int[] dColor = new int[quads];
        short[] dLuz = new short[quads];
        int[] dMid = new int[quads];
        int[] dUvU = new int[quads];
        int[] dUvV = new int[quads];
        byte[] dEje = new byte[quads];
        byte[] dSigno = new byte[quads];
        byte[] dMapa = new byte[quads];
        int[] dPlano = new int[quads];
        int[] dI = new int[quads];
        int[] dJ = new int[quads];
        int[] dCorner = new int[quads];

        HashMap<GreedySeccion.Clave, ArrayList<Integer>> grupos = new HashMap<>();
        int elegibles = 0;

        for (int q = 0; q < quads; q++) {
            int off = q * VERTS_QUAD;
            int w3q = leeInt(src, off + 12);
            // materialId (w3 bits 16..17) NONE y sin fusionar ya (bit 114 = w3 bit 18). (o_-)
            if (((w3q >>> 16) & 3) != 0 || ((w3q >>> 18) & 1) != 0) {
                continue;
            }
            int color = 0;
            short luz = 0;
            int uv2 = 0;
            int[] px = new int[4];
            int[] py = new int[4];
            int[] pz = new int[4];
            int[] us = new int[4];
            int[] vs = new int[4];
            boolean ok = true;
            for (int v = 0; v < 4 && ok; v++) {
                int o = off + v * VERTS;
                int w0 = leeInt(src, o);
                int w1 = leeInt(src, o + 4);
                int w2 = leeInt(src, o + 8);
                int w3 = leeInt(src, o + 12);
                int qx = w0 & 0xFFF;
                int qy = (w0 >>> 12) & 0xFFF;
                int qz = ((w0 >>> 24) & 0xFF) | ((w1 & 0xF) << 8);
                if ((qx & 127) != 0 || (qy & 127) != 0 || (qz & 127) != 0) {
                    ok = false; // no cae en la rejilla de bloques: geometria rara (o_-)
                    break;
                }
                int c16 = (w1 >>> 20) | ((w2 & 0xF) << 12);
                short l16 = (short) ((w1 >>> 4) & 0xFFFF);
                int mu = (w2 >>> 28) | ((w3 & 0x3F) << 4);
                int mv = (w3 >>> 6) & 0x3FF;
                int m20 = mu | (mv << 10);
                int u = (w2 >>> 4) & 0xFFF;
                int vv = (w2 >>> 16) & 0xFFF;
                if (v == 0) {
                    color = c16;
                    luz = l16;
                    uv2 = m20;
                } else if (c16 != color || l16 != luz || m20 != uv2) {
                    ok = false; // el fragment pinta distinto en algun vertice (o_-)
                    break;
                }
                px[v] = qx >>> 7;
                py[v] = qy >>> 7;
                pz[v] = qz >>> 7;
                us[v] = u;
                vs[v] = vv;
            }
            if (ok && GreedySeccion.parseaGeometria(q, px, py, pz, us, vs, color, luz, uv2,
                    dColor, dLuz, dMid, dUvU, dUvV, dEje, dSigno, dMapa, dPlano, dI, dJ,
                    dCorner, grupos)) {
                elegibles++;
            }
        }

        if (elegibles < 2) {
            GreedySeccion.registra(quads, quads, 0);
            return vertexCount;
        }

        byte[] dst = new byte[src.length];
        int out = 0;
        int merged = 0;
        boolean[] consumido = new boolean[quads];

        for (HashMap.Entry<GreedySeccion.Clave, ArrayList<Integer>> e : grupos.entrySet()) {
            ArrayList<Integer> lista = e.getValue();
            if (lista.size() < 2) {
                continue;
            }
            ArrayList<long[]> rects = GreedySeccion.fusiona(lista, dI, dJ);
            for (long[] r : rects) {
                int q = (int) r[0];
                int i0 = (int) r[1];
                int j0 = (int) r[2];
                int w = (int) r[3];
                int h = (int) r[4];
                if (w * h <= 1) {
                    continue;
                }
                int uAxis = dMapa[q] & 1;
                int vAxis = (dMapa[q] >> 2) & 1;
                int repU = uAxis == 0 ? w : h;
                int repV = vAxis == 0 ? w : h;
                if (repU > MAX_REP || repV > MAX_REP) {
                    continue;
                }
                int ejeC = dEje[q] & 0xFF;
                int t1 = ejeC == 0 ? 1 : 0;
                int t2 = ejeC == 2 ? 1 : 2;
                int offQ = q * VERTS_QUAD;
                // bits 114..120 de `Vertice16` = w3 bits 18..24: greedy(1) + repU-1(3) + repV-1(3). (o_-)
                int marca = (1 | ((repU - 1) << 1) | ((repV - 1) << 4)) << 18;
                for (int v = 0; v < 4; v++) {
                    int od = out * VERTS;
                    System.arraycopy(src, offQ + v * VERTS, dst, od, VERTS);
                    int corner = (dCorner[q] >> (2 * v)) & 3;
                    int a = corner & 1;
                    int b = (corner >> 1) & 1;
                    int[] pos = new int[3];
                    pos[ejeC] = dPlano[q];
                    pos[t1] = i0 + a * w;
                    pos[t2] = j0 + b * h;
                    int qx = pos[0] << 7;
                    int qy = pos[1] << 7;
                    int qz = pos[2] << 7;
                    int w0 = (qx & 0xFFF) | ((qy & 0xFFF) << 12) | ((qz & 0xFF) << 24);
                    int w1 = (leeInt(dst, od + 4) & ~0xF) | ((qz >>> 8) & 0xF);
                    int w3 = (leeInt(dst, od + 12) & ~(0x7F << 18)) | marca;
                    ponInt(dst, od, w0);
                    ponInt(dst, od + 4, w1);
                    ponInt(dst, od + 12, w3);
                    out++;
                }
                merged++;
                for (int qq : lista) {
                    int ii = dI[qq] - i0;
                    int jj = dJ[qq] - j0;
                    if (ii >= 0 && ii < w && jj >= 0 && jj < h) {
                        consumido[qq] = true;
                    }
                }
            }
        }

        for (int q = 0; q < quads; q++) {
            if (!consumido[q]) {
                System.arraycopy(src, q * VERTS_QUAD, dst, out * VERTS, VERTS_QUAD);
                out += 4;
            }
        }
        org.lwjgl.system.MemoryUtil.memByteBuffer(base, out * VERTS).put(dst, 0, out * VERTS);
        GreedySeccion.registra(quads, out / 4, merged);
        return out;
    }

    private static int leeInt(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16)
                | ((b[o + 3] & 0xFF) << 24);
    }

    private static void ponInt(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }
}
