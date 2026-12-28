// [DELTA] MERMA (2026-12-22) - Module: neoforge
//
// CONSTRUCTOR DE MALLA A PASO s. Puro Java (sin cliente ni GPU) para poder medirlo aislado.
// Entrada: rejilla de alturas (n+1)x(n+1), tipo/tinte por celda, agua/hielo, arboles discretos y
// copas gruesas. Salida: vertices de 40 B (pos float3 + color int + rect UV float4 + tileUV
// float2) e indices int (formato de `CalderaBridge.uploadTexturedMesh`).
//
// FORMA CUBICA (2026-12-22 noche-2): el terreno lejano NO es un heightfield de rampas. Cada
// sub-celda tiene una altura entera (bilineal del campo en su centro, redondeada a bloque), una TAPA
// horizontal plana y PAREDES verticales (risers) en los bordes donde el vecino es mas bajo, con una
// capa de superficie (pasto/nieve/arena) y el resto de subsuelo (tierra/piedra). Tapas y paredes se
// fusionan con greedy (2D / 1D) y el sombreado es por celda: AO de valle + factor de cara 0.62/0.80
// como vanilla. El agua y el hielo se fusionan con greedy sobre la misma rejilla fina. Subdivision
// adaptativa (`subPara`): a paso 8/16 se refina a sub-celdas de 4/8 bloques (2x2) para que el lejano
// se vea escalonado y no low-poly sin inflar la arena. (o_-)
package team.visceral.organellium.render.merma;

public final class MermaMalla {

    public static final int VERT_BYTES = 40;
    private static final int FALDON = 32;
    private static final int MIN_SENTINELA = Integer.MIN_VALUE;

    /** Vertices/indices en LE, listos para subir al arena. (o_-) */
    public record Resultado(byte[] vOpaque, byte[] iOpaque, int nvOpaque, int niOpaque,
                            byte[] vAgua, byte[] iAgua, int nvAgua, int niAgua,
                            int quadsOpaque, int quadsAgua) {
    }

    private MermaMalla() {
    }

    /** Firma clasica (sin agua/hielo, sin arboles ni copas) para tests y llamadas simples. (o_-) */
    public static Resultado construir(int x0, int z0, int paso, int n, int[] topes,
                                      byte[] tipo, int[] tinte, int[] tinteAgua, int mar,
                                      MermaPaleta paleta) {
        return construir(x0, z0, paso, n, topes, tipo, tinte, tinteAgua, null, null, null,
                mar, paleta);
    }

    public static Resultado construir(int x0, int z0, int paso, int n, int[] topes,
                                      byte[] tipo, int[] tinte, int[] tinteAgua,
                                      byte[] agua, int[] arboles, int[] copas,
                                      int mar, MermaPaleta paleta) {
        return construir(x0, z0, paso, n, topes, tipo, tinte, tinteAgua,
                agua, arboles, copas, null, mar, paleta);
    }

    public static Resultado construir(int x0, int z0, int paso, int n, int[] topes,
                                      byte[] tipo, int[] tinte, int[] tinteAgua,
                                      byte[] agua, int[] arboles, int[] copas,
                                      byte[] luz, int mar, MermaPaleta paleta) {
        int m = n + 1;
        int sub = subPara(paso);
        int N = n * sub;
        int ancho = paso / sub;
        int nSub = N * N;
        int extra = (arboles == null ? 0 : arboles.length) + (copas == null ? 0 : copas.length);
        Escritor vOp = new Escritor(VERT_BYTES * Math.max(64, Math.min(nSub, 4096) * 2 + extra * 2));
        Escritor iOp = new Escritor(4 * Math.max(96, Math.min(nSub, 4096) * 3 + extra * 3));
        Escritor vAg = new Escritor(VERT_BYTES * 16);
        Escritor iAg = new Escritor(4 * 24);

        int[] H = new int[nSub];
        byte[] T = new byte[nSub];
        int[] C = new int[nSub];
        byte[] A = new byte[nSub];
        int[] TA = new int[nSub];
        byte[] BL = new byte[nSub];

        // 0) Rejilla fina: altura entera por sub-celda (bilineal en su centro) + tipo/tinte/agua.
        // (o_-)
        for (int j = 0; j < N; j++) {
            for (int i = 0; i < N; i++) {
                int idx = i + N * j;
                double fx = (i + 0.5) / sub;
                double fz = (j + 0.5) / sub;
                int i0 = (int) Math.floor(fx);
                int j0 = (int) Math.floor(fz);
                if (i0 < 0) {
                    i0 = 0;
                }
                if (i0 > n - 1) {
                    i0 = n - 1;
                }
                if (j0 < 0) {
                    j0 = 0;
                }
                if (j0 > n - 1) {
                    j0 = n - 1;
                }
                int i1 = Math.min(n, i0 + 1);
                int j1 = Math.min(n, j0 + 1);
                double tx = fx - i0;
                double tz = fz - j0;
                double w00 = (1.0 - tx) * (1.0 - tz);
                double w10 = tx * (1.0 - tz);
                double w01 = (1.0 - tx) * tz;
                double w11 = tx * tz;
                double suma = 0.0;
                double pesos = 0.0;
                int v00 = topes[i0 + m * j0];
                int v10 = topes[i1 + m * j0];
                int v01 = topes[i0 + m * j1];
                int v11 = topes[i1 + m * j1];
                if (v00 != MIN_SENTINELA) {
                    suma += v00 * w00;
                    pesos += w00;
                }
                if (v10 != MIN_SENTINELA) {
                    suma += v10 * w10;
                    pesos += w10;
                }
                if (v01 != MIN_SENTINELA) {
                    suma += v01 * w01;
                    pesos += w01;
                }
                if (v11 != MIN_SENTINELA) {
                    suma += v11 * w11;
                    pesos += w11;
                }
                H[idx] = pesos > 0.0 ? (int) Math.round(suma / pesos) : MIN_SENTINELA;

                int ci = Math.min(n - 1, i / sub);
                int cj = Math.min(n - 1, j / sub);
                int cidx = ci + n * cj;
                int tp = tipo[cidx] & 0xFF;
                T[idx] = (byte) tp;

                double gx = fx - 0.5;
                double gz = fz - 0.5;
                int c0 = (int) Math.floor(gx);
                int d0 = (int) Math.floor(gz);
                if (c0 < 0) {
                    c0 = 0;
                }
                if (c0 > n - 1) {
                    c0 = n - 1;
                }
                if (d0 < 0) {
                    d0 = 0;
                }
                if (d0 > n - 1) {
                    d0 = n - 1;
                }
                int c1 = Math.min(n - 1, c0 + 1);
                int d1 = Math.min(n - 1, d0 + 1);
                double ux = gx - c0;
                double uz = gz - d0;
                if (ux < 0.0) {
                    ux = 0.0;
                }
                if (ux > 1.0) {
                    ux = 1.0;
                }
                if (uz < 0.0) {
                    uz = 0.0;
                }
                if (uz > 1.0) {
                    uz = 1.0;
                }
                int k00 = c0 + n * d0;
                int k10 = c1 + n * d0;
                int k01 = c0 + n * d1;
                int k11 = c1 + n * d1;
                boolean mismoTipo = (tipo[k00] & 0xFF) == tp && (tipo[k10] & 0xFF) == tp
                        && (tipo[k01] & 0xFF) == tp && (tipo[k11] & 0xFF) == tp;
                int rgbTinte;
                if (mismoTipo) {
                    rgbTinte = bilinearRgb(tinte[k00] & 0xFFFFFF, tinte[k10] & 0xFFFFFF,
                            tinte[k01] & 0xFFFFFF, tinte[k11] & 0xFFFFFF, ux, uz);
                } else {
                    rgbTinte = tinte[cidx] & 0xFFFFFF;
                }
                C[idx] = cuantizarRgb(rgbTinte);

                int a = agua == null
                        ? ((H[idx] != MIN_SENTINELA && H[idx] < mar
                                && tinteAgua[cidx] != 0) ? 1 : 0)
                        : (agua[cidx] & 0xFF);
                A[idx] = (byte) a;
                TA[idx] = tinteAgua[cidx];
                int bl = 0;
                if (luz != null && luz.length == nSub) {
                    bl = luz[idx] & 0xFF;
                }
                if (tp == MermaPaleta.LAVA && bl < 15) {
                    bl = 15;
                }
                BL[idx] = (byte) Math.min(15, bl);
            }
        }

        // Sombra por sub-celda: AO de valle (vecinos mas altos) + cresta. (o_-)
        float[] somb = new float[nSub];
        for (int j = 0; j < N; j++) {
            for (int i = 0; i < N; i++) {
                int idx = i + N * j;
                int h = H[idx];
                if (h == MIN_SENTINELA) {
                    somb[idx] = 1.0f;
                    continue;
                }
                float s = 1.0f;
                s -= aoVecino(H, N, i - 1, j, h, 0.035f, 0.012f, 0.15f);
                s -= aoVecino(H, N, i + 1, j, h, 0.035f, 0.012f, 0.15f);
                s -= aoVecino(H, N, i, j - 1, h, 0.035f, 0.012f, 0.15f);
                s -= aoVecino(H, N, i, j + 1, h, 0.035f, 0.012f, 0.15f);
                s -= aoVecino(H, N, i - 1, j - 1, h, 0.020f, 0.006f, 0.06f);
                s -= aoVecino(H, N, i + 1, j - 1, h, 0.020f, 0.006f, 0.06f);
                s -= aoVecino(H, N, i - 1, j + 1, h, 0.020f, 0.006f, 0.06f);
                s -= aoVecino(H, N, i + 1, j + 1, h, 0.020f, 0.006f, 0.06f);
                int bajos = 0;
                if (esMasBajo(H, N, i - 1, j, h)) {
                    bajos++;
                }
                if (esMasBajo(H, N, i + 1, j, h)) {
                    bajos++;
                }
                if (esMasBajo(H, N, i, j - 1, h)) {
                    bajos++;
                }
                if (esMasBajo(H, N, i, j + 1, h)) {
                    bajos++;
                }
                if (bajos == 4) {
                    s += 0.03f;
                } else if (bajos == 3) {
                    s += 0.015f;
                }
                somb[idx] = Math.max(0.62f, Math.min(1.04f, s));
            }
        }

        int quadsOp = 0;
        int quadsAg = 0;

        // 1) Tapas horizontales planas, greedy 2D por (altura, tipo, sombra, tinte). (o_-)
        long[] claveTapa = new long[nSub];
        for (int k = 0; k < nSub; k++) {
            int h = H[k];
            if (h == MIN_SENTINELA) {
                continue;
            }
            int a = A[k] & 0xFF;
            if (a == 2 && h < mar) {
                continue; // el hielo tapa el fondo (o_-)
            }
            int tp = T[k] & 0xFF;
            int rgb = C[k];
            int sq = sombraQ(somb[k]);
            int rgb6 = (((rgb >> 18) & 0x3F) << 12)
                    | (((rgb >> 10) & 0x3F) << 6)
                    | ((rgb >> 2) & 0x3F);
            int hq = Math.max(0, Math.min(1023, h + 128));
            claveTapa[k] = ((long) hq << 28) | ((long) tp << 23)
                    | ((long) sq << 19) | (long) rgb6 | ((long) (BL[k] & 0xF) << 38);
        }
        boolean[] usadoTapa = new boolean[nSub];
        for (int z = 0; z < N; z++) {
            for (int x = 0; x < N; x++) {
                int idx = x + N * z;
                if (usadoTapa[idx] || claveTapa[idx] == 0L) {
                    continue;
                }
                long clave = claveTapa[idx];
                int w = 1;
                while (x + w < N && !usadoTapa[idx + w] && claveTapa[idx + w] == clave) {
                    w++;
                }
                int d = 1;
                altoT:
                while (z + d < N) {
                    int base = x + N * (z + d);
                    for (int q = 0; q < w; q++) {
                        int jj = base + q;
                        if (usadoTapa[jj] || claveTapa[jj] != clave) {
                            break altoT;
                        }
                    }
                    d++;
                }
                for (int dz = 0; dz < d; dz++) {
                    int base = x + N * (z + dz);
                    for (int q = 0; q < w; q++) {
                        usadoTapa[base + q] = true;
                    }
                }
                int tp = T[idx] & 0xFF;
                emitirQuadPlano(vOp, iOp, paleta.arriba(tp),
                        x * ancho, z * ancho, (x + w) * ancho, (z + d) * ancho, H[idx],
                        colorConLuz(C[idx], 15, BL[idx] & 0xFF),
                        (float) (w * ancho), (float) (d * ancho), somb[idx]);
                quadsOp++;
            }
        }

        // 2) Paredes verticales interiores (risers) en X y Z, greedy a lo largo del borde. (o_-)
        quadsOp += paredesX(vOp, iOp, paleta, H, T, BL, N, ancho);
        quadsOp += paredesZ(vOp, iOp, paleta, H, T, BL, N, ancho);

        // 3) Faldon perimetral (corta de la tesela, al ras del terreno). (o_-)
        quadsOp += faldon(vOp, iOp, paleta, H, T, BL, A, N, ancho);

        // 4) Agua: greedy por tinte/luz; el color por profundidad va INTERPOLADO POR VERTICE
        // (profundidad bilineal de las celdas vecinas) para que no haya parches planos por
        // bandas de profundidad ni bordes rectos dentro de la tesela. (o_-)
        long[] claveAgua = new long[nSub];
        for (int k = 0; k < nSub; k++) {
            if ((A[k] & 0xFF) != 1) {
                continue;
            }
            int h = H[k];
            if (h == MIN_SENTINELA || h >= mar) {
                continue;
            }
            claveAgua[k] = 1L + (long) (TA[k] & 0xFFFFFF)
                    + ((long) (BL[k] & 0xF) << 25);
        }
        boolean[] usadoAgua = new boolean[nSub];
        for (int z = 0; z < N; z++) {
            for (int x = 0; x < N; x++) {
                int idx = x + N * z;
                if (usadoAgua[idx] || claveAgua[idx] == 0L) {
                    continue;
                }
                long clave = claveAgua[idx];
                int w = 1;
                while (x + w < N && !usadoAgua[idx + w] && claveAgua[idx + w] == clave) {
                    w++;
                }
                int d = 1;
                altoA:
                while (z + d < N) {
                    int base = x + N * (z + d);
                    for (int q = 0; q < w; q++) {
                        int jj = base + q;
                        if (usadoAgua[jj] || claveAgua[jj] != clave) {
                            break altoA;
                        }
                    }
                    d++;
                }
                for (int dz = 0; dz < d; dz++) {
                    int base = x + N * (z + dz);
                    for (int q = 0; q < w; q++) {
                        usadoAgua[base + q] = true;
                    }
                }
                int tinteAg = TA[idx] & 0xFFFFFF;
                int luzAg = BL[idx] & 0xFF;
                int[] cols = new int[4];
                cols[0] = colorConLuz(escala(tinteAg,
                        factorAguaEn(topes, m, n, sub, x, z, mar)), 15, luzAg);
                cols[1] = colorConLuz(escala(tinteAg,
                        factorAguaEn(topes, m, n, sub, x + w, z, mar)), 15, luzAg);
                cols[2] = colorConLuz(escala(tinteAg,
                        factorAguaEn(topes, m, n, sub, x + w, z + d, mar)), 15, luzAg);
                cols[3] = colorConLuz(escala(tinteAg,
                        factorAguaEn(topes, m, n, sub, x, z + d, mar)), 15, luzAg);
                emitirQuadAgua(vAg, iAg, paleta.agua(),
                        x * ancho, z * ancho, (x + w) * ancho, (z + d) * ancho, mar,
                        cols, (float) (w * ancho), (float) (d * ancho));
                quadsAg++;
            }
        }

        // 5) Hielo: plano opaco en el nivel del mar, greedy por tinte. (o_-)
        if (agua != null) {
            long[] claveHielo = new long[nSub];
            for (int k = 0; k < nSub; k++) {
                if ((A[k] & 0xFF) == 2 && H[k] != MIN_SENTINELA && H[k] < mar) {
                    claveHielo[k] = 1L + (long) (TA[k] & 0xFFFFFF)
                            + ((long) (BL[k] & 0xF) << 25);
                }
            }
            boolean[] usadoH = new boolean[nSub];
            for (int z = 0; z < N; z++) {
                for (int x = 0; x < N; x++) {
                    int idx = x + N * z;
                    if (usadoH[idx] || claveHielo[idx] == 0L) {
                        continue;
                    }
                    long clave = claveHielo[idx];
                    int w = 1;
                    while (x + w < N && !usadoH[idx + w] && claveHielo[idx + w] == clave) {
                        w++;
                    }
                    int d = 1;
                    altoH:
                    while (z + d < N) {
                        int base = x + N * (z + d);
                        for (int q = 0; q < w; q++) {
                            int jj = base + q;
                            if (usadoH[jj] || claveHielo[jj] != clave) {
                                break altoH;
                            }
                        }
                        d++;
                    }
                    for (int dz = 0; dz < d; dz++) {
                        int base = x + N * (z + dz);
                        for (int q = 0; q < w; q++) {
                            usadoH[base + q] = true;
                        }
                    }
                    int rgb = escala(TA[idx] & 0xFFFFFF, 0.95f);
                    emitirQuadPlano(vOp, iOp, paleta.hielo(),
                            x * ancho, z * ancho, (x + w) * ancho, (z + d) * ancho, mar,
                            colorConLuz(rgb, 15, BL[idx] & 0xFF),
                            (float) (w * ancho), (float) (d * ancho), 1.0f);
                    quadsOp++;
                }
            }
        }

        // 6) Arboles discretos (banda paso 2): apoyo en la tapa real de la sub-celda. (o_-)
        if (arboles != null) {
            for (int k = 0; k + 4 < arboles.length; k += 5) {
                int xr = arboles[k];
                int zr = arboles[k + 1];
                int yBase = arboles[k + 2];
                int codigo = arboles[k + 3];
                int fol = arboles[k + 4];
                int si = Math.max(0, Math.min(N - 1, xr / ancho));
                int sj = Math.max(0, Math.min(N - 1, zr / ancho));
                int hSub = H[si + N * sj];
                if (hSub != MIN_SENTINELA) {
                    yBase = hSub;
                }
                int esp = codigo & 0xFF;
                int altura = (codigo >> 8) & 0xFF;
                quadsOp += arbol(vOp, iOp, paleta, esp, xr, zr, yBase, altura, fol,
                        BL[si + N * sj] & 0xFF);
            }
        }

        // 7) Copas gruesas (prismas de hoja sobre la celda; pasos 4..16). (o_-)
        if (copas != null) {
            for (int k = 0; k + 3 < copas.length; k += 4) {
                int ci = copas[k];
                int cj = copas[k + 1];
                int codigo = copas[k + 2];
                int fol = copas[k + 3];
                if (ci < 0 || ci >= n || cj < 0 || cj >= n) {
                    continue;
                }
                int esp = codigo & 0xFF;
                int hCopa = (codigo >> 8) & 0xFF;
                int si = Math.min(N - 1, ci * sub + sub / 2);
                int sj = Math.min(N - 1, cj * sub + sub / 2);
                int hSub = H[si + N * sj];
                int baseY;
                if (hSub != MIN_SENTINELA) {
                    baseY = hSub;
                } else {
                    int t00 = topes[ci + m * cj];
                    int t10 = topes[(ci + 1) + m * cj];
                    int t11 = topes[(ci + 1) + m * (cj + 1)];
                    int t01 = topes[ci + m * (cj + 1)];
                    baseY = (altura(t00) + altura(t10) + altura(t11) + altura(t01)) / 4;
                }
                // Copas: huella recortada por hash (paso >= 8) y techo estrechado segun especie
                // (abeto/jungla en cono; el resto mas leve) para que no se lean como losas
                // rectangulares; mismo coste de quads (4 lados trapezoidales + techo). (o_-)
                int ih = mezcla(ci, cj, fol);
                int xa = ci * paso;
                int za = cj * paso;
                int xb = xa + paso;
                int zb = za + paso;
                int alto = hCopa;
                if (paso >= 8) {
                    int rec = paso / 4;
                    xa += (ih & 3) % (rec + 1);
                    za += ((ih >>> 2) & 3) % (rec + 1);
                    xb -= ((ih >>> 4) & 3) % (rec + 1);
                    zb -= ((ih >>> 6) & 3) % (rec + 1);
                    alto += ((ih >>> 8) & 3) - 1;
                    if (alto < 2) {
                        alto = 2;
                    }
                }
                boolean cono = esp == MermaPaleta.ARBOL_ABETO || esp == MermaPaleta.ARBOL_JUNGLA;
                float fBase = cono ? 0.30f : 0.14f;
                float fSpan = cono ? 0.12f : 0.10f;
                int it = ih >>> 12;
                float fx0 = fBase + ((it & 7) / 7.0f) * fSpan;
                float fx1 = fBase + (((it >>> 3) & 7) / 7.0f) * fSpan;
                float fz0 = fBase + (((it >>> 6) & 7) / 7.0f) * fSpan;
                float fz1 = fBase + (((it >>> 9) & 7) / 7.0f) * fSpan;
                float wX = xb - xa;
                float wZ = zb - za;
                float tx0 = xa + wX * fx0;
                float tx1 = xb - wX * fx1;
                float tz0 = za + wZ * fz0;
                float tz1 = zb - wZ * fz1;
                int yTop = baseY + alto;
                quadsOp += copa(vOp, iOp, paleta, esp, xa, za, xb, zb,
                        tx0, tz0, tx1, tz1, baseY, yTop, fol, BL[si + N * sj] & 0xFF);
            }
        }

        return new Resultado(vOp.bytes(), iOp.bytes(), vOp.nInts / (VERT_BYTES / 4), iOp.nInts,
                vAg.bytes(), iAg.bytes(), vAg.nInts / (VERT_BYTES / 4), iAg.nInts,
                quadsOp, quadsAg);
    }

    /**
     * Subdivision de la rejilla de altura: a paso 8/16/32 se refina a sub-celdas de 4/8/16
     * bloques (2x2) para que el lejano se lea escalonado y no low-poly sin inflar la arena.
     * [DELTA] MERMA (2026-12-23) item 1024: desde el paso 64 no se subdivide (64 bloques a
     * 5-10 km son ~9 px); asi la vista de 1024 chunks cabe en VRAM sin millones de quads. (o_-)
     */
    static int subPara(int paso) {
        if (paso >= 64) {
            return 1;
        }
        if (paso >= 8 && paso % 2 == 0) {
            return 2;
        }
        return 1;
    }

    private static float aoVecino(int[] H, int N, int x, int z, int h,
                                  float base, float porBloque, float tope) {
        if (x < 0 || x >= N || z < 0 || z >= N) {
            return 0.0f;
        }
        int hn = H[x + N * z];
        if (hn == MIN_SENTINELA) {
            return 0.0f;
        }
        int d = hn - h;
        if (d <= 0) {
            return 0.0f;
        }
        return Math.min(tope, base + porBloque * d); // (o_-)
    }

    private static boolean esMasBajo(int[] H, int N, int x, int z, int h) {
        if (x < 0 || x >= N || z < 0 || z >= N) {
            return false;
        }
        int hn = H[x + N * z];
        return hn != MIN_SENTINELA && hn < h; // (o_-)
    }

    private static int sombraQ(float s) {
        int q = Math.round((s - 0.60f) / 0.03f);
        return Math.max(0, Math.min(15, q)); // (o_-)
    }

    /** Mezcla determinista barata de dos indices de celda y un tinte (forma de copa lejana). (o_-) */
    private static int mezcla(int a, int b, int c) {
        int h = a * 374761393 + b * 668265263 + c * 1274126177;
        h = (h ^ (h >>> 13)) * 1274126177;
        return h ^ (h >>> 16); // (o_-)
    }

    private static int interp(int a, int b, int c, int d, double tx, double tz) {
        double v = (a * (1.0 - tx) + b * tx) * (1.0 - tz)
                + (c * (1.0 - tx) + d * tx) * tz;
        return Math.max(0, Math.min(255, (int) Math.round(v))); // (o_-)
    }

    private static int bilinearRgb(int c00, int c10, int c01, int c11, double tx, double tz) {
        int r = interp((c00 >> 16) & 0xFF, (c10 >> 16) & 0xFF,
                (c01 >> 16) & 0xFF, (c11 >> 16) & 0xFF, tx, tz);
        int g = interp((c00 >> 8) & 0xFF, (c10 >> 8) & 0xFF,
                (c01 >> 8) & 0xFF, (c11 >> 8) & 0xFF, tx, tz);
        int b = interp(c00 & 0xFF, c10 & 0xFF, c01 & 0xFF, c11 & 0xFF, tx, tz);
        return (r << 16) | (g << 8) | b; // (o_-)
    }

    private static int cuantizarRgb(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        r = Math.min(255, ((r + 2) >> 2) << 2);
        g = Math.min(255, ((g + 2) >> 2) << 2);
        b = Math.min(255, ((b + 2) >> 2) << 2);
        return (r << 16) | (g << 8) | b; // (o_-)
    }

    private static int tpSubsuelo(int tp) {
        switch (tp) {
            case MermaPaleta.GRASS, MermaPaleta.PODZOL, MermaPaleta.COARSE_DIRT,
                    MermaPaleta.DIRT, MermaPaleta.MYCELIUM, MermaPaleta.SNOW,
                    MermaPaleta.COPA -> {
                return MermaPaleta.DIRT;
            }
            case MermaPaleta.SAND, MermaPaleta.RED_SAND -> {
                return MermaPaleta.SANDSTONE;
            }
            default -> {
                return tp;
            }
        }
    }

    private static int paredesX(Escritor v, Escritor ind, MermaPaleta paleta,
                                int[] H, byte[] T, byte[] BL, int N, int ancho) {
        int q = 0;
        int nbx = N - 1;
        if (nbx <= 0) {
            return 0;
        }
        byte[] dir = new byte[nbx * N];
        for (int z = 0; z < N; z++) {
            for (int x = 0; x < nbx; x++) {
                int a = x + N * z;
                int b = (x + 1) + N * z;
                int ha = H[a];
                int hb = H[b];
                if (ha == MIN_SENTINELA || hb == MIN_SENTINELA) {
                    continue;
                }
                if (ha > hb) {
                    dir[x + nbx * z] = 1;
                } else if (hb > ha) {
                    dir[x + nbx * z] = -1;
                }
            }
        }
        boolean[] usadoS = new boolean[dir.length];
        for (int z = 0; z < N; z++) {
            for (int x = 0; x < nbx; x++) {
                int b = x + nbx * z;
                int d = dir[b];
                if (d == 0 || usadoS[b]) {
                    continue;
                }
                int altoIdx = d > 0 ? (x + N * z) : ((x + 1) + N * z);
                int bajoIdx = d > 0 ? ((x + 1) + N * z) : (x + N * z);
                int hAlto = H[altoIdx];
                int tp = T[altoIdx] & 0xFF;
                int bl = BL[altoIdx] & 0xFF;
                // si el subsuelo es el mismo material y la pared es alta, la capa inferior la
                // cubre entera: se marca usada para que el greedy no la cruce. (o_-)
                if (tpSubsuelo(tp) == tp && hAlto - H[bajoIdx] > 1) {
                    usadoS[b] = true;
                    continue;
                }
                int run = 1;
                while (z + run < N) {
                    int b2 = x + nbx * (z + run);
                    if (usadoS[b2] || dir[b2] != d) {
                        break;
                    }
                    int a2 = d > 0 ? (x + N * (z + run)) : ((x + 1) + N * (z + run));
                    if (H[a2] != hAlto || (T[a2] & 0xFF) != tp
                            || (BL[a2] & 0xFF) != bl) {
                        break;
                    }
                    run++;
                }
                for (int dz = 0; dz < run; dz++) {
                    usadoS[x + nbx * (z + dz)] = true;
                }
                float factor = d > 0 ? 0.60f : 0.62f;
                emitirParedX(v, ind, paleta.lado(tp), (x + 1) * ancho,
                        z * ancho, (z + run) * ancho, hAlto - 1, hAlto, 0xFFFFFF, factor, bl);
                q++;
            }
        }
        boolean[] usadoI = new boolean[dir.length];
        for (int z = 0; z < N; z++) {
            for (int x = 0; x < nbx; x++) {
                int b = x + nbx * z;
                int d = dir[b];
                if (d == 0 || usadoI[b]) {
                    continue;
                }
                int altoIdx = d > 0 ? (x + N * z) : ((x + 1) + N * z);
                int bajoIdx = d > 0 ? ((x + 1) + N * z) : (x + N * z);
                int hAlto = H[altoIdx];
                int hBajo = H[bajoIdx];
                if (hAlto - hBajo <= 1) {
                    continue;
                }
                int tpSub = tpSubsuelo(T[altoIdx] & 0xFF);
                boolean entera = tpSub == (T[altoIdx] & 0xFF);
                int bl = BL[altoIdx] & 0xFF;
                int run = 1;
                while (z + run < N) {
                    int b2 = x + nbx * (z + run);
                    if (usadoI[b2] || dir[b2] != d) {
                        break;
                    }
                    int a2 = d > 0 ? (x + N * (z + run)) : ((x + 1) + N * (z + run));
                    int lo2 = d > 0 ? ((x + 1) + N * (z + run)) : (x + N * (z + run));
                    if (H[a2] != hAlto || H[lo2] != hBajo
                            || tpSubsuelo(T[a2] & 0xFF) != tpSub
                            || (tpSubsuelo(T[a2] & 0xFF) == (T[a2] & 0xFF)) != entera
                            || (BL[a2] & 0xFF) != bl) {
                        break;
                    }
                    run++;
                }
                for (int dz = 0; dz < run; dz++) {
                    usadoI[x + nbx * (z + dz)] = true;
                }
                float factor = d > 0 ? 0.60f : 0.62f;
                emitirParedX(v, ind, paleta.lado(tpSub), (x + 1) * ancho,
                        z * ancho, (z + run) * ancho, hBajo, entera ? hAlto : hAlto - 1,
                        0xFFFFFF, factor, bl);
                q++;
            }
        }
        return q;
    }

    private static int paredesZ(Escritor v, Escritor ind, MermaPaleta paleta,
                                int[] H, byte[] T, byte[] BL, int N, int ancho) {
        int q = 0;
        int nbz = N - 1;
        if (nbz <= 0) {
            return 0;
        }
        byte[] dir = new byte[N * nbz];
        for (int z = 0; z < nbz; z++) {
            for (int x = 0; x < N; x++) {
                int a = x + N * z;
                int b = x + N * (z + 1);
                int ha = H[a];
                int hb = H[b];
                if (ha == MIN_SENTINELA || hb == MIN_SENTINELA) {
                    continue;
                }
                if (ha > hb) {
                    dir[x + N * z] = 1;
                } else if (hb > ha) {
                    dir[x + N * z] = -1;
                }
            }
        }
        boolean[] usadoS = new boolean[dir.length];
        for (int z = 0; z < nbz; z++) {
            for (int x = 0; x < N; x++) {
                int b = x + N * z;
                int d = dir[b];
                if (d == 0 || usadoS[b]) {
                    continue;
                }
                int altoIdx = d > 0 ? (x + N * z) : (x + N * (z + 1));
                int bajoIdx = d > 0 ? (x + N * (z + 1)) : (x + N * z);
                int hAlto = H[altoIdx];
                int tp = T[altoIdx] & 0xFF;
                int bl = BL[altoIdx] & 0xFF;
                // pared alta de un solo material: la cubre la capa inferior. (o_-)
                if (tpSubsuelo(tp) == tp && hAlto - H[bajoIdx] > 1) {
                    usadoS[b] = true;
                    continue;
                }
                int run = 1;
                while (x + run < N) {
                    int b2 = (x + run) + N * z;
                    if (usadoS[b2] || dir[b2] != d) {
                        break;
                    }
                    int a2 = d > 0 ? ((x + run) + N * z) : ((x + run) + N * (z + 1));
                    if (H[a2] != hAlto || (T[a2] & 0xFF) != tp
                            || (BL[a2] & 0xFF) != bl) {
                        break;
                    }
                    run++;
                }
                for (int dx = 0; dx < run; dx++) {
                    usadoS[(x + dx) + N * z] = true;
                }
                emitirParedZ(v, ind, paleta.lado(tp), (z + 1) * ancho,
                        x * ancho, (x + run) * ancho, hAlto - 1, hAlto, 0xFFFFFF, 0.80f, bl);
                q++;
            }
        }
        boolean[] usadoI = new boolean[dir.length];
        for (int z = 0; z < nbz; z++) {
            for (int x = 0; x < N; x++) {
                int b = x + N * z;
                int d = dir[b];
                if (d == 0 || usadoI[b]) {
                    continue;
                }
                int altoIdx = d > 0 ? (x + N * z) : (x + N * (z + 1));
                int bajoIdx = d > 0 ? (x + N * (z + 1)) : (x + N * z);
                int hAlto = H[altoIdx];
                int hBajo = H[bajoIdx];
                if (hAlto - hBajo <= 1) {
                    continue;
                }
                int tpSub = tpSubsuelo(T[altoIdx] & 0xFF);
                boolean entera = tpSub == (T[altoIdx] & 0xFF);
                int bl = BL[altoIdx] & 0xFF;
                int run = 1;
                while (x + run < N) {
                    int b2 = (x + run) + N * z;
                    if (usadoI[b2] || dir[b2] != d) {
                        break;
                    }
                    int a2 = d > 0 ? ((x + run) + N * z) : ((x + run) + N * (z + 1));
                    int lo2 = d > 0 ? ((x + run) + N * (z + 1)) : ((x + run) + N * z);
                    if (H[a2] != hAlto || H[lo2] != hBajo
                            || tpSubsuelo(T[a2] & 0xFF) != tpSub
                            || (tpSubsuelo(T[a2] & 0xFF) == (T[a2] & 0xFF)) != entera
                            || (BL[a2] & 0xFF) != bl) {
                        break;
                    }
                    run++;
                }
                for (int dx = 0; dx < run; dx++) {
                    usadoI[(x + dx) + N * z] = true;
                }
                emitirParedZ(v, ind, paleta.lado(tpSub), (z + 1) * ancho,
                        x * ancho, (x + run) * ancho, hBajo, entera ? hAlto : hAlto - 1,
                        0xFFFFFF, 0.80f, bl);
                q++;
            }
        }
        return q;
    }

    private static int faldon(Escritor v, Escritor ind, MermaPaleta paleta,
                              int[] H, byte[] T, byte[] BL, byte[] A,
                              int N, int ancho) {
        int q = 0;
        float lado = (float) (N * ancho);
        for (int ladoIdx = 0; ladoIdx < 2; ladoIdx++) {
            boolean oeste = ladoIdx == 0;
            float xPlano = oeste ? 0.0f : lado;
            float factor = oeste ? 0.62f : 0.60f;
            int z = 0;
            while (z < N) {
                int cell = oeste ? (N * z) : ((N - 1) + N * z);
                int hBase = H[cell];
                if (hBase == MIN_SENTINELA) {
                    z++;
                    continue;
                }
                int tp = T[cell] & 0xFF;
                int bl = BL[cell] & 0xFF;
                int a = A[cell] & 0xFF;
                // Faldon al ras del FONDO (hBase), tambien en celdas de agua: el muro no debe
                // subir a la superficie (haria una linea opaca en cada arista de tesela). (o_-)
                int hTop = hBase;
                int rectTipo = tp;
                int rgbBase = 0xFFFFFF;
                int run = 1;
                while (z + run < N) {
                    int c2 = oeste ? (N * (z + run)) : ((N - 1) + N * (z + run));
                    int h2 = H[c2];
                    if (h2 == MIN_SENTINELA || h2 != hBase) {
                        break;
                    }
                    int a2 = A[c2] & 0xFF;
                    if ((T[c2] & 0xFF) != tp || a2 != a
                            || (BL[c2] & 0xFF) != bl) {
                        break;
                    }
                    run++;
                }
                float[] rectSup = paleta.lado(rectTipo);
                float[] rectInf = paleta.lado(tpSubsuelo(rectTipo));
                emitirParedX(v, ind, rectSup, xPlano, z * ancho, (z + run) * ancho,
                        hTop - 1, hTop, rgbBase, factor, bl);
                q++;
                if (FALDON > 1) {
                    emitirParedX(v, ind, rectInf, xPlano, z * ancho, (z + run) * ancho,
                            hTop - FALDON, hTop - 1, rgbBase, factor, bl);
                    q++;
                }
                z += run;
            }
        }
        for (int ladoIdx = 0; ladoIdx < 2; ladoIdx++) {
            boolean norte = ladoIdx == 0;
            float zPlano = norte ? 0.0f : lado;
            int x = 0;
            while (x < N) {
                int cell = norte ? x : (x + N * (N - 1));
                int hBase = H[cell];
                if (hBase == MIN_SENTINELA) {
                    x++;
                    continue;
                }
                int tp = T[cell] & 0xFF;
                int bl = BL[cell] & 0xFF;
                int a = A[cell] & 0xFF;
                int hTop = hBase;
                int rectTipo = tp;
                int rgbBase = 0xFFFFFF;
                int run = 1;
                while (x + run < N) {
                    int c2 = norte ? (x + run) : ((x + run) + N * (N - 1));
                    int h2 = H[c2];
                    if (h2 == MIN_SENTINELA || h2 != hBase) {
                        break;
                    }
                    int a2 = A[c2] & 0xFF;
                    if ((T[c2] & 0xFF) != tp || a2 != a
                            || (BL[c2] & 0xFF) != bl) {
                        break;
                    }
                    run++;
                }
                float[] rectSup = paleta.lado(rectTipo);
                float[] rectInf = paleta.lado(tpSubsuelo(rectTipo));
                emitirParedZ(v, ind, rectSup, zPlano, x * ancho, (x + run) * ancho,
                        hTop - 1, hTop, rgbBase, 0.80f, bl);
                q++;
                if (FALDON > 1) {
                    emitirParedZ(v, ind, rectInf, zPlano, x * ancho, (x + run) * ancho,
                            hTop - FALDON, hTop - 1, rgbBase, 0.80f, bl);
                    q++;
                }
                x += run;
            }
        }
        return q;
    }

    private static int altura(int v) {
        return v == MIN_SENTINELA ? -64 : v; // (o_-)
    }

    private static int colorConLuz(int rgb) {
        return colorConLuz(rgb, 15, 0); // (o_-)
    }

    private static int colorConLuz(int rgb, int sky, int block) {
        // byte alto = luz: sky en nibble bajo, block en nibble alto. (o_-)
        int l = ((block & 0xF) << 4) | (sky & 0xF);
        return (l << 24) | (rgb & 0xFFFFFF);
    }

    private static int escala(int rgb, int milesimas) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        r = Math.min(255, Math.max(0, (r * milesimas + 500) / 1000));
        g = Math.min(255, Math.max(0, (g * milesimas + 500) / 1000));
        b = Math.min(255, Math.max(0, (b * milesimas + 500) / 1000));
        return (r << 16) | (g << 8) | b;
    }

    private static int escala(int rgb, float factor) {
        return escala(rgb, (int) Math.round(factor * 1000.0));
    }

    private static void emitirQuadPlano(Escritor v, Escritor ind, float[] rect,
                                        int x0, int z0, int x1, int z1, int y, int color,
                                        float tileU, float tileV, float sombra) {
        int base = v.nInts / (VERT_BYTES / 4);
        int c = sombra >= 0.999f ? color : escala(color & 0xFFFFFF, sombra) | (color & 0xFF000000);
        v.vertice(x0, y, z0, c, rect, 0.0f, 0.0f);
        v.vertice(x1, y, z0, c, rect, tileU, 0.0f);
        v.vertice(x1, y, z1, c, rect, tileU, tileV);
        v.vertice(x0, y, z1, c, rect, 0.0f, tileV);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
    }

    private static void emitirParedX(Escritor v, Escritor ind, float[] rect,
                                     float xPlano, float z0, float z1,
                                     int yAbajo, int yArriba, int rgbBase, float factor, int bl) {
        int base = v.nInts / (VERT_BYTES / 4);
        int c = colorConLuz(escala(rgbBase, factor), 15, bl);
        float alto = yArriba - yAbajo;
        float anchoP = z1 - z0;
        v.vertice(xPlano, yAbajo, z0, c, rect, 0.0f, alto);
        v.vertice(xPlano, yAbajo, z1, c, rect, anchoP, alto);
        v.vertice(xPlano, yArriba, z1, c, rect, anchoP, 0.0f);
        v.vertice(xPlano, yArriba, z0, c, rect, 0.0f, 0.0f);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
    }

    private static void emitirParedZ(Escritor v, Escritor ind, float[] rect,
                                     float zPlano, float x0, float x1,
                                     int yAbajo, int yArriba, int rgbBase, float factor, int bl) {
        int base = v.nInts / (VERT_BYTES / 4);
        int c = colorConLuz(escala(rgbBase, factor), 15, bl);
        float alto = yArriba - yAbajo;
        float anchoP = x1 - x0;
        v.vertice(x0, yAbajo, zPlano, c, rect, 0.0f, alto);
        v.vertice(x1, yAbajo, zPlano, c, rect, anchoP, alto);
        v.vertice(x1, yArriba, zPlano, c, rect, anchoP, 0.0f);
        v.vertice(x0, yArriba, zPlano, c, rect, 0.0f, 0.0f);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
    }

    /** Caja con caras de lado + techo opcional (textura indicada). Devuelve quads emitidas. (o_-) */
    private static int caja(Escritor v, Escritor ind, float[] rectTope, float[] rectLado,
                            int x0, int z0, int x1, int z1, int y0, int y1,
                            int rgbTope, float sombraLadoX, float sombraLadoZ,
                            boolean techo, boolean fondo, int bl) {
        int q = 0;
        int base = v.nInts / (VERT_BYTES / 4);
        int colorTope = colorConLuz(rgbTope, 15, bl);
        int colorX = colorConLuz(escala(rgbTope, sombraLadoX), 15, bl);
        int colorZ = colorConLuz(escala(rgbTope, sombraLadoZ), 15, bl);
        float anchoX = x1 - x0;
        float anchoZ = z1 - z0;
        float alto = y1 - y0;
        if (techo) {
            v.vertice(x0, y1, z0, colorTope, rectTope, 0.0f, 0.0f);
            v.vertice(x1, y1, z0, colorTope, rectTope, anchoX, 0.0f);
            v.vertice(x1, y1, z1, colorTope, rectTope, anchoX, anchoZ);
            v.vertice(x0, y1, z1, colorTope, rectTope, 0.0f, anchoZ);
            ind.int32(base);
            ind.int32(base + 1);
            ind.int32(base + 2);
            ind.int32(base);
            ind.int32(base + 2);
            ind.int32(base + 3);
            base += 4;
            q++;
        }
        if (fondo) {
            v.vertice(x0, y0, z0, colorTope, rectTope, 0.0f, 0.0f);
            v.vertice(x0, y0, z1, colorTope, rectTope, 0.0f, anchoZ);
            v.vertice(x1, y0, z1, colorTope, rectTope, anchoX, anchoZ);
            v.vertice(x1, y0, z0, colorTope, rectTope, anchoX, 0.0f);
            ind.int32(base);
            ind.int32(base + 1);
            ind.int32(base + 2);
            ind.int32(base);
            ind.int32(base + 2);
            ind.int32(base + 3);
            base += 4;
            q++;
        }
        // -x (o_-)
        v.vertice(x0, y0, z0, colorX, rectLado, 0.0f, alto);
        v.vertice(x0, y0, z1, colorX, rectLado, anchoZ, alto);
        v.vertice(x0, y1, z1, colorX, rectLado, anchoZ, 0.0f);
        v.vertice(x0, y1, z0, colorX, rectLado, 0.0f, 0.0f);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
        base += 4;
        q++;
        // +x (o_-)
        v.vertice(x1, y0, z0, colorX, rectLado, 0.0f, alto);
        v.vertice(x1, y1, z0, colorX, rectLado, 0.0f, 0.0f);
        v.vertice(x1, y1, z1, colorX, rectLado, anchoZ, 0.0f);
        v.vertice(x1, y0, z1, colorX, rectLado, anchoZ, alto);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
        base += 4;
        q++;
        // -z (o_-)
        v.vertice(x0, y0, z0, colorZ, rectLado, 0.0f, alto);
        v.vertice(x0, y1, z0, colorZ, rectLado, 0.0f, 0.0f);
        v.vertice(x1, y1, z0, colorZ, rectLado, anchoX, 0.0f);
        v.vertice(x1, y0, z0, colorZ, rectLado, anchoX, alto);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
        base += 4;
        q++;
        // +z (o_-)
        v.vertice(x0, y0, z1, colorZ, rectLado, 0.0f, alto);
        v.vertice(x1, y0, z1, colorZ, rectLado, anchoX, alto);
        v.vertice(x1, y1, z1, colorZ, rectLado, anchoX, 0.0f);
        v.vertice(x0, y1, z1, colorZ, rectLado, 0.0f, 0.0f);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
        base += 4;
        q++;
        return q;
    }

    /** Arbol discreto: tronco + cajas de copa segun especie. (o_-) */
    private static int arbol(Escritor v, Escritor ind, MermaPaleta paleta, int esp,
                             int xr, int zr, int yBase, int altura, int fol, int bl) {
        int q = 0;
        float[] tronco = paleta.tronco(esp);
        float[] hoja = paleta.hoja(esp);
        float[] topeCopa = paleta.hoja(esp);
        int folCopa = escala(fol, 0.78f);
        int yTop = yBase + altura;
        // tronco 1x1 (4 caras) hasta la base de la copa. (o_-)
        q += caja(v, ind, tronco, tronco, xr, zr, xr + 1, zr + 1, yBase, yTop,
                0xFFFFFF, 0.64f, 0.74f, false, false, bl);
        switch (esp) {
            case MermaPaleta.ARBOL_ABETO -> {
                q += caja(v, ind, topeCopa, hoja,
                        xr - 2, zr - 2, xr + 3, zr + 3, yTop - 4, yTop - 2,
                        folCopa, 0.56f, 0.70f, true, false, bl);
                q += caja(v, ind, topeCopa, hoja,
                        xr - 1, zr - 1, xr + 2, zr + 2, yTop - 2, yTop,
                        folCopa, 0.56f, 0.70f, true, false, bl);
                q += caja(v, ind, topeCopa, hoja,
                        xr, zr, xr + 1, zr + 1, yTop, yTop + 2,
                        folCopa, 0.56f, 0.70f, true, false, bl);
            }
            case MermaPaleta.ARBOL_BIRCH -> {
                q += caja(v, ind, topeCopa, hoja,
                        xr - 1, zr - 1, xr + 2, zr + 2, yTop - 1, yTop + 2,
                        folCopa, 0.56f, 0.70f, true, false, bl);
            }
            case MermaPaleta.ARBOL_ACACIA -> {
                q += caja(v, ind, topeCopa, hoja,
                        xr - 2, zr - 2, xr + 3, zr + 3, yTop - 1, yTop + 1,
                        folCopa, 0.56f, 0.70f, true, false, bl);
                q += caja(v, ind, topeCopa, hoja,
                        xr - 1, zr - 1, xr + 2, zr + 2, yTop + 1, yTop + 2,
                        folCopa, 0.56f, 0.70f, true, false, bl);
            }
            case MermaPaleta.ARBOL_JUNGLA, MermaPaleta.ARBOL_OSCURO -> {
                q += caja(v, ind, topeCopa, hoja,
                        xr - 2, zr - 2, xr + 3, zr + 3, yTop - 3, yTop,
                        folCopa, 0.56f, 0.70f, true, false, bl);
                q += caja(v, ind, topeCopa, hoja,
                        xr - 1, zr - 1, xr + 2, zr + 2, yTop, yTop + 2,
                        folCopa, 0.56f, 0.70f, true, false, bl);
            }
            default -> {
                q += caja(v, ind, topeCopa, hoja,
                        xr - 2, zr - 2, xr + 3, zr + 3, yTop - 2, yTop,
                        folCopa, 0.56f, 0.70f, true, false, bl);
                q += caja(v, ind, topeCopa, hoja,
                        xr - 1, zr - 1, xr + 2, zr + 2, yTop, yTop + 2,
                        folCopa, 0.56f, 0.70f, true, false, bl);
            }
        }
        return q;
    }

    /**
     * Corona de copa gruesa (paso >= 4): base (x0..x1,z0..z1) y techo estrechado
     * (tx0..tx1,tz0..tz1). Lados trapezoidales con sprite de hoja + techo de follaje. (o_-)
     */
    private static int copa(Escritor v, Escritor ind, MermaPaleta paleta, int esp,
                            float x0, float z0, float x1, float z1,
                            float tx0, float tz0, float tx1, float tz1,
                            int baseY, int yTop, int fol, int bl) {
        int q = 0;
        float[] hoja = paleta.hoja(esp);
        float[] tope = paleta.arriba(MermaPaleta.COPA);
        int colorTope = colorConLuz(fol, 15, bl);
        int colorX = colorConLuz(escala(fol, 0.55f), 15, bl);
        int colorZ = colorConLuz(escala(fol, 0.68f), 15, bl);
        int base = v.nInts / (VERT_BYTES / 4);
        float anchoX = x1 - x0;
        float anchoZ = z1 - z0;
        float alto = yTop - baseY;
        float twX = tx1 - tx0;
        float twZ = tz1 - tz0;
        // techo (mas estrecho que la base): textura opaca de follaje. (o_-)
        v.vertice(tx0, yTop, tz0, colorTope, tope, 0.0f, 0.0f);
        v.vertice(tx1, yTop, tz0, colorTope, tope, twX, 0.0f);
        v.vertice(tx1, yTop, tz1, colorTope, tope, twX, twZ);
        v.vertice(tx0, yTop, tz1, colorTope, tope, 0.0f, twZ);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3);
        base += 4;
        q++;
        // lados inclinados con sprite de hoja real (cutout en lod_tex.fsh). (o_-)
        emitirCaraCopa(v, ind, hoja, x0, baseY, z0, x0, baseY, z1,
                tx0, yTop, tz0, tx0, yTop, tz1, colorX, anchoZ, alto);
        emitirCaraCopa(v, ind, hoja, x1, baseY, z0, x1, baseY, z1,
                tx1, yTop, tz0, tx1, yTop, tz1, colorX, anchoZ, alto);
        emitirCaraCopa(v, ind, hoja, x0, baseY, z0, x1, baseY, z0,
                tx0, yTop, tz0, tx1, yTop, tz0, colorZ, anchoX, alto);
        emitirCaraCopa(v, ind, hoja, x0, baseY, z1, x1, baseY, z1,
                tx0, yTop, tz1, tx1, yTop, tz1, colorZ, anchoX, alto);
        q += 4;
        return q;
    }

    /** Cara de copa entre una arista de base (a0->b0) y su arista de techo (a1->b1). (o_-) */
    private static void emitirCaraCopa(Escritor v, Escritor ind, float[] rect,
                                       float ax0, float ay0, float az0,
                                       float bx0, float by0, float bz0,
                                       float ax1, float ay1, float az1,
                                       float bx1, float by1, float bz1,
                                       int color, float ancho, float alto) {
        int base = v.nInts / (VERT_BYTES / 4);
        v.vertice(ax0, ay0, az0, color, rect, 0.0f, alto);
        v.vertice(bx0, by0, bz0, color, rect, ancho, alto);
        v.vertice(bx1, by1, bz1, color, rect, ancho, 0.0f);
        v.vertice(ax1, ay1, az1, color, rect, 0.0f, 0.0f);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3); // (o_-)
    }

    /**
     * Factor de color del agua por profundidad (0 = orilla .. 30+ = mar abierto). (o_-)
     */
    private static float factorAgua(float prof) {
        float t = prof / 30.0f;
        if (t < 0.0f) {
            t = 0.0f;
        } else if (t > 1.0f) {
            t = 1.0f;
        }
        return 1.0f - 0.50f * t; // (o_-)
    }

    /**
     * Profundidad de agua en una ESQUINA de la rejilla fina ANCLADA AL MUNDO: bilineal de
     * `topes` en la posicion de mundo de la esquina. Como `topes` esta alineado en coordenadas
     * de mundo, dos teselas vecinas dan EL MISMO valor en su arista compartida (sin costura).
     * (o_-)
     */
    private static float factorAguaEn(int[] topes, int m, int n, int sub,
                                      int ci, int cj, int mar) {
        float fx = (float) ci / (float) sub;
        float fz = (float) cj / (float) sub;
        int i0 = (int) Math.floor(fx);
        int j0 = (int) Math.floor(fz);
        if (i0 < 0) {
            i0 = 0;
        } else if (i0 > n - 1) {
            i0 = n - 1;
        }
        if (j0 < 0) {
            j0 = 0;
        } else if (j0 > n - 1) {
            j0 = n - 1;
        }
        int i1 = Math.min(n, i0 + 1);
        int j1 = Math.min(n, j0 + 1);
        float tx = fx - i0;
        float tz = fz - j0;
        float w00 = (1.0f - tx) * (1.0f - tz);
        float w10 = tx * (1.0f - tz);
        float w01 = (1.0f - tx) * tz;
        float w11 = tx * tz;
        int v00 = topes[i0 + m * j0];
        int v10 = topes[i1 + m * j0];
        int v01 = topes[i0 + m * j1];
        int v11 = topes[i1 + m * j1];
        float suma = 0.0f;
        float pesos = 0.0f;
        if (v00 != MIN_SENTINELA) {
            suma += v00 * w00;
            pesos += w00;
        }
        if (v10 != MIN_SENTINELA) {
            suma += v10 * w10;
            pesos += w10;
        }
        if (v01 != MIN_SENTINELA) {
            suma += v01 * w01;
            pesos += w01;
        }
        if (v11 != MIN_SENTINELA) {
            suma += v11 * w11;
            pesos += w11;
        }
        float prof = pesos > 0.0f ? Math.max(0.0f, mar - suma / pesos) : 0.0f;
        return factorAgua(prof); // (o_-)
    }

    /** Quad de agua con color por vertice (gradiente de profundidad). (o_-) */
    private static void emitirQuadAgua(Escritor v, Escritor ind, float[] rect,
                                       float x0, float z0, float x1, float z1, float y,
                                       int[] cols, float tileU, float tileV) {
        int base = v.nInts / (VERT_BYTES / 4);
        v.vertice(x0, y, z0, cols[0], rect, 0.0f, 0.0f);
        v.vertice(x1, y, z0, cols[1], rect, tileU, 0.0f);
        v.vertice(x1, y, z1, cols[2], rect, tileU, tileV);
        v.vertice(x0, y, z1, cols[3], rect, 0.0f, tileV);
        ind.int32(base);
        ind.int32(base + 1);
        ind.int32(base + 2);
        ind.int32(base);
        ind.int32(base + 2);
        ind.int32(base + 3); // (o_-)
    }

    /** Escritor LE de floats/ints creciente. Se cuentan ints para no recalcular posiciones. (o_-) */
    private static final class Escritor {
        private byte[] datos;
        int nInts;

        Escritor(int bytesIniciales) {
            this.datos = new byte[Math.max(16, bytesIniciales)];
        }

        private void asegurar(int bytes) {
            int pos = nInts * 4 + bytes;
            if (pos > datos.length) {
                int nuevo = Math.max(pos, datos.length * 2);
                byte[] copia = new byte[nuevo];
                System.arraycopy(datos, 0, copia, 0, nInts * 4);
                datos = copia;
            }
        }

        void int32(int v) {
            asegurar(4);
            int p = nInts * 4;
            datos[p] = (byte) v;
            datos[p + 1] = (byte) (v >>> 8);
            datos[p + 2] = (byte) (v >>> 16);
            datos[p + 3] = (byte) (v >>> 24);
            nInts++;
        }

        void flotante(float f) {
            int32(Float.floatToRawIntBits(f));
        }

        void vertice(float x, float y, float z, int color, float[] rect,
                     float tu, float tv) {
            flotante(x);
            flotante(y);
            flotante(z);
            int32(color);
            flotante(rect[0]);
            flotante(rect[1]);
            flotante(rect[2]);
            flotante(rect[3]);
            flotante(tu);
            flotante(tv);
        }

        byte[] bytes() {
            byte[] out = new byte[nInts * 4];
            System.arraycopy(datos, 0, out, 0, out.length);
            return out;
        }
    }
}
