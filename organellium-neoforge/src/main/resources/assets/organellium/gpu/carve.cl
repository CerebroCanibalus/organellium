// [DELTA] (2026-10-28) CARVERS/G1 - enumeracion de carveEllipsoid en GPU (cuevas Y canones).
//
// Un work-item por CHUNK: recorre SUS elipsoides en orden (el orden manda: mascara + ultimo gana)
// y escribe las posiciones en su slot. El RNG NO esta aqui (vive en las caminatas de CPU).
//
// Elipsoide = 8 doubles: cx, cy, cz, rx(x/z), rz(y), piso, tipo, tunel.
//   tipo 0 (cueva): skip = dy <= piso || dx2+dy2+dz2 >= 1
//   tipo 1 (canon): skip = (dx2+dz2)*anchuras[tunel*genDepth + y-minY-1] + dy2/6 >= 1
// El test d3^2+d4^2 >= 1 es COMPARTIDO por los dos (WorldCarver L100).
//
// FP64 obligatorio: vanilla calcula en double. ESPEJO de CarveGraph.enumerar.

#define CAMPOS 8

inline long org_pack(int x, int y, int z) {
    return ((((long) x) & 0x3FFFFFFL) << 38)
         | ((((long) z) & 0x3FFFFFFL) << 12)
         | (((long) y) & 0xFFFL);
}

__kernel void carve(__global const double *elip,
                    __global const double *anchuras,
                    __global const int *rango,
                    __global const int *coords,
                    __global long *out,
                    __global int *outCount,
                    const int cap,
                    const int minY,
                    const int genDepth) {
    const int c = get_global_id(0);
    const int ini = rango[2 * c];
    const int fin = rango[2 * c + 1];
    const int cx = coords[2 * c];
    const int cz = coords[2 * c + 1];
    const int minBlockX = cx << 4;
    const int minBlockZ = cz << 4;
    const double medioX = (double) minBlockX + 8.0;
    const double medioZ = (double) minBlockZ + 8.0;
    __global long *dst = out + ((long) cap) * ((long) c);
    int n = 0;

    for (int e = ini; e < fin; e++) {
        const int b = e * CAMPOS;
        const double ex = elip[b];
        const double ey = elip[b + 1];
        const double ez = elip[b + 2];
        const double rx = elip[b + 3];
        const double rz = elip[b + 4];
        const double piso = elip[b + 5];
        const int canon = elip[b + 6] == 1.0;
        const int tunel = (int) elip[b + 7];
        const int base = canon ? tunel * genDepth : -1;
        const double d2 = 16.0 + rx * 2.0;
        if (fabs(ex - medioX) > d2 || fabs(ez - medioZ) > d2) {
            continue;
        }
        const int k = max((int) floor(ex - rx) - minBlockX - 1, 0);
        const int l = min((int) floor(ex + rx) - minBlockX, 15);
        const int i1 = max((int) floor(ey - rz) - 1, minY + 1);
        const int k1 = min((int) floor(ey + rz) + 1, minY + genDepth - 8);
        const int l1 = max((int) floor(ez - rx) - minBlockZ - 1, 0);
        const int i2 = min((int) floor(ez + rx) - minBlockZ, 15);

        for (int j2 = k; j2 <= l; j2++) {
            const int x = minBlockX + j2;
            const double d3 = ((double) x + 0.5 - ex) / rx;
            for (int l2 = l1; l2 <= i2; l2++) {
                const int z = minBlockZ + l2;
                const double d4 = ((double) z + 0.5 - ez) / rx;
                const double horiz = d3 * d3 + d4 * d4;
                if (horiz >= 1.0) {
                    continue;
                }
                for (int j3 = k1; j3 > i1; j3--) {
                    const double d5 = ((double) j3 - 0.5 - ey) / rz;
                    int skip;
                    if (canon) {
                        const int fila = j3 - minY - 1;
                        if (fila < 0 || fila >= genDepth || base < 0) {
                            continue;
                        }
                        skip = (horiz * anchuras[base + fila] + d5 * d5 / 6.0) >= 1.0;
                    } else {
                        skip = (d5 <= piso) || (horiz + d5 * d5 >= 1.0);
                    }
                    if (skip) {
                        continue;
                    }
                    if (n < cap) {
                        dst[n] = org_pack(x, j3, z);
                    }
                    n++;
                }
            }
        }
    }

    outCount[c] = n; // si n > cap el host lo detecta y cae a CPU para ESE lote (x_x)
}
