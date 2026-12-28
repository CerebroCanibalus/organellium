// [DELTA] FASE A TAMIZ (2026-12-24) - Module: neoforge
//
// GREEDY MESHING DE SECCION (mascara de ocupacion -> quads fusionados).
//
// Reemplaza la parte de "mesher greedy" de la FASE A: tras el mesher normal de `BuildTask`, la
// capa OPACA (buffer COMPRIMIDO de 20 B/vertice, mismo layout que `CompressedVertexBuilder`) se
// recorre y los quads coplanares IDENTICOS se funden en rectangulos de hasta 8x8 bloques. Dos
// quads solo se funden si comparten TODO lo que pinta el fragment: plano y signo de normal,
// color (tinte/AO), luz de los 4 vertices, sprite (UV2 mid + rect UV), material NONE, y el mapeo
// UV<->ejes (misma orientacion/giro). Los quads con luz/AO no planos (no identicos por vertice)
// NO se tocan => la fusion no cambia ni un canal de color.
//
// La textura se repite en el shader con el bit 25 de la palabra UV2 y la repeticion en 3+3 bits
// (bits 26..28 = repU-1, 29..31 = repV-1); el bit 24 es el materialId (0/1, sigue intacto) y los
// bits 0..23 siguen siendo el midCoord. Un quad no fusionado queda BYTE A BYTE igual. (^-^)
package net.vulkanmod.render.chunk.build;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;

public final class GreedySeccion {

    public static final int VERTS = 20;
    public static final int MAX_REP = 8;
    /** Flag global (OFF por defecto; kill-switch del mesher greedy). (o_-) */
    public static final boolean ACTIVO =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.mesher.tamiz.greedy", false);

    private static final int BIT_GREEDY = 0x02000000;
    private static final int OFS_X = 0;
    private static final int OFS_Y = 2;
    private static final int OFS_Z = 4;
    private static final int OFS_LUZ = 6;
    private static final int OFS_COLOR = 8;
    private static final int OFS_U = 12;
    private static final int OFS_V = 14;
    private static final int OFS_UV2 = 16;

    private static final java.util.concurrent.atomic.AtomicLong Q_ANTES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong Q_DESPUES =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong MERGED =
            new java.util.concurrent.atomic.AtomicLong();

    static final class Clave {
        int eje;
        int plano;
        int signo;
        int mapa;
        int color;
        int luz;
        int mid;
        int uvU;
        int uvV;

        @Override
        public int hashCode() {
            int h = eje * 31 + plano;
            h = h * 31 + signo;
            h = h * 31 + mapa;
            h = h * 31 + color;
            h = h * 31 + luz;
            h = h * 31 + mid;
            h = h * 31 + uvU;
            h = h * 31 + uvV;
            return h;
        }

        @Override
        public boolean equals(Object o) {
            if (!(o instanceof Clave c)) {
                return false;
            }
            return eje == c.eje && plano == c.plano && signo == c.signo && mapa == c.mapa
                    && color == c.color && luz == c.luz && mid == c.mid
                    && uvU == c.uvU && uvV == c.uvV; // (^_^)
        }
    }

    private GreedySeccion() {
    }

    /** Resumen de la ventana para `[greedy]`, o null si no hubo trabajo. (o_-) */
    public static String consumirResumen() {
        long qa = Q_ANTES.getAndSet(0L);
        if (qa == 0L) {
            return null;
        }
        long qd = Q_DESPUES.getAndSet(0L);
        long mg = MERGED.getAndSet(0L);
        double pct = 100.0 * (qa - qd) / (double) qa;
        // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): los bytes por quad son 64 con el formato de
        // 16 B y 80 con el de 20 B; los dos caminos alimentan este mismo contador. (o_-)
        long bytesQuad = net.vulkanmod.render.vertex.CustomVertexFormat.terrain16Activo() ? 64L : 80L;
        return String.format(java.util.Locale.ROOT,
                "quads=%d->%d fusionados=%d ahorro=%.1f%% bytes=%d->%d",
                qa, qd, mg, pct, qa * bytesQuad, qd * bytesQuad); // (o_-)
    }

    /** [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): alimenta la sonda `[greedy]` desde otro formato. (o_-) */
    static void registra(int antes, int despues, int fusionados) {
        Q_ANTES.addAndGet(antes);
        Q_DESPUES.addAndGet(despues);
        MERGED.addAndGet(fusionados);
    }

    /**
     * Reescribe en sitio el buffer de vertices `base` (quads = vertexCount/4, 20 B/vertice).
     * Devuelve el nuevo vertexCount (<= el de entrada). (o_-)
     */
    public static int reescribir(long base, int vertexCount) {
        if (vertexCount < 8 || (vertexCount & 3) != 0) {
            return vertexCount;
        }
        int quads = vertexCount / 4;
        byte[] src = new byte[quads * 4 * VERTS];
        java.nio.ByteBuffer vista = org.lwjgl.system.MemoryUtil.memByteBuffer(base, src.length);
        vista.get(src);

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

        HashMap<Clave, ArrayList<Integer>> grupos = new HashMap<>();
        int elegibles = 0;

        for (int q = 0; q < quads; q++) {
            int off = q * 80;
            int color = leeInt(src, off + OFS_COLOR);
            short luz = leeShort(src, off + OFS_LUZ);
            int uv2 = leeInt(src, off + OFS_UV2);
            boolean ok = (uv2 & 0xFF000000) == 0; // materialId NONE (nunca se pisa material)
            int[] px = new int[4];
            int[] py = new int[4];
            int[] pz = new int[4];
            int[] us = new int[4];
            int[] vs = new int[4];
            for (int v = 0; v < 4 && ok; v++) {
                int o = off + v * VERTS;
                int rx = leeShort(src, o + OFS_X);
                int ry = leeShort(src, o + OFS_Y);
                int rz = leeShort(src, o + OFS_Z);
                if (!entero(rx) || !entero(ry) || !entero(rz)) {
                    ok = false;
                    break;
                }
                px[v] = (rx + 8192) >> 11;
                py[v] = (ry + 8192) >> 11;
                pz[v] = (rz + 8192) >> 11;
                us[v] = leeShort(src, o + OFS_U) & 0xFFFF;
                vs[v] = leeShort(src, o + OFS_V) & 0xFFFF;
                if (leeInt(src, o + OFS_COLOR) != color
                        || leeShort(src, o + OFS_LUZ) != luz
                        || leeInt(src, o + OFS_UV2) != uv2) {
                    ok = false;
                }
            }
            if (ok && parseaGeometria(q, px, py, pz, us, vs, color, luz, uv2,
                    dColor, dLuz, dMid, dUvU, dUvV, dEje, dSigno, dMapa, dPlano, dI, dJ,
                    dCorner, grupos)) {
                elegibles++;
            }
        }

        if (elegibles < 2) {
            Q_ANTES.addAndGet(quads); // (o_-)
            Q_DESPUES.addAndGet(quads);
            return vertexCount;
        }

        byte[] dst = new byte[src.length];
        int out = 0;
        int merged = 0;
        boolean[] consumido = new boolean[quads];

        for (HashMap.Entry<Clave, ArrayList<Integer>> e : grupos.entrySet()) {
            ArrayList<Integer> lista = e.getValue();
            if (lista.size() < 2) {
                continue;
            }
            ArrayList<long[]> rects = fusiona(lista, dI, dJ);
            for (long[] r : rects) {
                int q = (int) r[0];
                int i0 = (int) r[1];
                int j0 = (int) r[2];
                int w = (int) r[3];
                int h = (int) r[4];
                if (w * h > 1) {
                    int uAxis = dMapa[q] & 1;
                    int vAxis = (dMapa[q] >> 2) & 1;
                    int repU = uAxis == 0 ? w : h;
                    int repV = vAxis == 0 ? w : h;
                    if (repU <= MAX_REP && repV <= MAX_REP) {
                        int ejeC = dEje[q] & 0xFF;
                        int t1 = ejeC == 0 ? 1 : 0;
                        int t2 = ejeC == 2 ? 1 : 2;
                        int uv2Nuevo = dMid[q] | BIT_GREEDY
                                | ((repU - 1) << 26) | ((repV - 1) << 29);
                        int offQ = q * 80;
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
                            ponShort(dst, od + OFS_X, (short) (pos[0] * 2048 - 8192));
                            ponShort(dst, od + OFS_Y, (short) (pos[1] * 2048 - 8192));
                            ponShort(dst, od + OFS_Z, (short) (pos[2] * 2048 - 8192));
                            ponInt(dst, od + OFS_UV2, uv2Nuevo);
                            out++;
                        }
                        merged++;
                        // solo los rects que de verdad se emiten consumen sus celdas; un 1x1
                        // se copia intacto mas abajo. (o_-)
                        for (int qq : lista) {
                            int ii = dI[qq] - i0;
                            int jj = dJ[qq] - j0;
                            if (ii >= 0 && ii < w && jj >= 0 && jj < h) {
                                consumido[qq] = true;
                            }
                        }
                    }
                }
            }
        }
        for (int q = 0; q < quads; q++) {
            if (!consumido[q]) {
                System.arraycopy(src, q * 80, dst, out * VERTS, 80);
                out += 4;
            }
        }
        java.nio.ByteBuffer v = org.lwjgl.system.MemoryUtil.memByteBuffer(base, out * VERTS);
        v.put(dst, 0, out * VERTS);
        Q_ANTES.addAndGet(quads);
        Q_DESPUES.addAndGet(out / 4);
        MERGED.addAndGet(merged);
        return out;
    }

    /**
     * Greedy 2D del grupo: celdas (i,j) -> rectangulos (seed, i0, j0, w, h) con w,h <= 8.
     * Devuelve TODOS los rectangulos (tambien 1x1) en orden deterministico. (o_-)
     */
    static ArrayList<long[]> fusiona(ArrayList<Integer> lista, int[] dI, int[] dJ) {
        HashMap<Long, Integer> celda = new HashMap<>();
        long[] claves = new long[lista.size()];
        for (int n = 0; n < lista.size(); n++) {
            int q = lista.get(n);
            long k = (((long) dJ[q]) << 32) | (dI[q] & 0xFFFFFFFFL);
            celda.put(k, q);
            claves[n] = k;
        }
        Arrays.sort(claves);
        HashSet<Long> usados = new HashSet<>();
        ArrayList<long[]> out = new ArrayList<>();
        for (long k : claves) {
            if (usados.contains(k)) {
                continue;
            }
            int j = (int) (k >> 32);
            int i = (int) k;
            int q = celda.get(k);
            int w = 1;
            while (w < MAX_REP) {
                long kk = ((long) j << 32) | (i + w);
                if (!celda.containsKey(kk) || usados.contains(kk)) {
                    break;
                }
                w++;
            }
            int h = 1;
            alto:
            while (h < MAX_REP) {
                long base = ((long) (j + h) << 32);
                for (int x = 0; x < w; x++) {
                    long kk = base | (i + x);
                    if (!celda.containsKey(kk) || usados.contains(kk)) {
                        break alto;
                    }
                }
                h++;
            }
            for (int yy = 0; yy < h; yy++) {
                for (int xx = 0; xx < w; xx++) {
                    usados.add(((long) (j + yy) << 32) | (i + xx));
                }
            }
            out.add(new long[]{q, i, j, w, h});
        }
        return out;
    }

    static boolean parseaGeometria(int q, int[] px, int[] py, int[] pz, int[] us, int[] vs,
                                           int color, short luz, int uv2,
                                           int[] dColor, short[] dLuz, int[] dMid,
                                           int[] dUvU, int[] dUvV, byte[] dEje, byte[] dSigno,
                                           byte[] dMapa, int[] dPlano, int[] dI, int[] dJ,
                                           int[] dCorner,
                                           HashMap<Clave, ArrayList<Integer>> grupos) {
        int[][] p = {px, py, pz};
        int ejeC = -1;
        for (int e = 0; e < 3; e++) {
            if (p[e][0] == p[e][1] && p[e][0] == p[e][2] && p[e][0] == p[e][3]) {
                if (ejeC >= 0) {
                    return false; // degenerado (dos ejes constantes) (o_-)
                }
                ejeC = e;
            }
        }
        if (ejeC < 0) {
            return false;
        }
        int t1 = ejeC == 0 ? 1 : 0;
        int t2 = ejeC == 2 ? 1 : 2;
        int min1 = Math.min(Math.min(p[t1][0], p[t1][1]), Math.min(p[t1][2], p[t1][3]));
        int max1 = Math.max(Math.max(p[t1][0], p[t1][1]), Math.max(p[t1][2], p[t1][3]));
        int min2 = Math.min(Math.min(p[t2][0], p[t2][1]), Math.min(p[t2][2], p[t2][3]));
        int max2 = Math.max(Math.max(p[t2][0], p[t2][1]), Math.max(p[t2][2], p[t2][3]));
        if (max1 - min1 != 1 || max2 - min2 != 1) {
            return false; // no es una cara de bloque completa (o_-)
        }
        int[] ka = new int[4];
        int[] kb = new int[4];
        int vistos = 0;
        for (int v = 0; v < 4; v++) {
            ka[v] = p[t1][v] - min1;
            kb[v] = p[t2][v] - min2;
            if (ka[v] < 0 || ka[v] > 1 || kb[v] < 0 || kb[v] > 1) {
                return false;
            }
            vistos |= 1 << (ka[v] | (kb[v] << 1));
        }
        if (vistos != 15) {
            return false;
        }
        int uLo = Math.min(Math.min(us[0], us[1]), Math.min(us[2], us[3]));
        int uHi = Math.max(Math.max(us[0], us[1]), Math.max(us[2], us[3]));
        int vLo = Math.min(Math.min(vs[0], vs[1]), Math.min(vs[2], vs[3]));
        int vHi = Math.max(Math.max(vs[0], vs[1]), Math.max(vs[2], vs[3]));
        if (uLo == uHi || vLo == vHi) {
            return false;
        }
        int[] eu = new int[4];
        int[] ev = new int[4];
        int uvistos = 0;
        for (int v = 0; v < 4; v++) {
            eu[v] = us[v] == uHi ? 1 : (us[v] == uLo ? 0 : -1);
            ev[v] = vs[v] == vHi ? 1 : (vs[v] == vLo ? 0 : -1);
            if (eu[v] < 0 || ev[v] < 0) {
                return false;
            }
            uvistos |= 1 << (eu[v] | (ev[v] << 1));
        }
        if (uvistos != 15) {
            return false;
        }
        int uAxis;
        int uFlip;
        if (constanteXor(eu, ka)) {
            uAxis = 0;
            uFlip = eu[0] ^ ka[0];
        } else if (constanteXor(eu, kb)) {
            uAxis = 1;
            uFlip = eu[0] ^ kb[0];
        } else {
            return false;
        }
        int vAxis;
        int vFlip;
        if (constanteXor(ev, kb)) {
            vAxis = 1;
            vFlip = ev[0] ^ kb[0];
        } else if (constanteXor(ev, ka)) {
            vAxis = 0;
            vFlip = ev[0] ^ ka[0];
        } else {
            return false;
        }
        if (uAxis == vAxis) {
            return false;
        }
        int[] u = {px[1] - px[0], py[1] - py[0], pz[1] - pz[0]};
        int[] w = {px[2] - px[0], py[2] - py[0], pz[2] - pz[0]};
        int[] n = {u[1] * w[2] - u[2] * w[1], u[2] * w[0] - u[0] * w[2],
                u[0] * w[1] - u[1] * w[0]};
        int signo = n[ejeC] > 0 ? 1 : (n[ejeC] < 0 ? -1 : 0);
        if (signo == 0) {
            return false;
        }
        dColor[q] = color;
        dLuz[q] = luz;
        dMid[q] = uv2 & 0xFFFFFF;
        dUvU[q] = (uLo & 0xFFFF) | ((uHi & 0xFFFF) << 16);
        dUvV[q] = (vLo & 0xFFFF) | ((vHi & 0xFFFF) << 16);
        dEje[q] = (byte) ejeC;
        dSigno[q] = (byte) signo;
        dMapa[q] = (byte) (uAxis | (uFlip << 1) | (vAxis << 2) | (vFlip << 3));
        dPlano[q] = p[ejeC][0];
        dI[q] = min1;
        dJ[q] = min2;
        int corner = 0;
        for (int v = 0; v < 4; v++) {
            corner |= (ka[v] | (kb[v] << 1)) << (2 * v);
        }
        dCorner[q] = corner;
        Clave k = new Clave();
        k.eje = ejeC;
        k.plano = p[ejeC][0];
        k.signo = signo;
        k.mapa = dMapa[q] & 0xFF;
        k.color = color;
        k.luz = luz;
        k.mid = dMid[q];
        k.uvU = dUvU[q];
        k.uvV = dUvV[q];
        grupos.computeIfAbsent(k, x -> new ArrayList<>()).add(q);
        return true;
    }

    private static boolean constanteXor(int[] a, int[] b) {
        int c = a[0] ^ b[0];
        return (a[1] ^ b[1]) == c && (a[2] ^ b[2]) == c && (a[3] ^ b[3]) == c;
    }

    private static boolean entero(int raw) {
        return ((raw + 8192) & 2047) == 0;
    }

    private static short leeShort(byte[] b, int o) {
        return (short) ((b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8));
    }

    private static int leeInt(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8) | ((b[o + 2] & 0xFF) << 16)
                | ((b[o + 3] & 0xFF) << 24);
    }

    private static void ponShort(byte[] b, int o, short v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
    }

    private static void ponInt(byte[] b, int o, int v) {
        b[o] = (byte) v;
        b[o + 1] = (byte) (v >>> 8);
        b[o + 2] = (byte) (v >>> 16);
        b[o + 3] = (byte) (v >>> 24);
    }
}
