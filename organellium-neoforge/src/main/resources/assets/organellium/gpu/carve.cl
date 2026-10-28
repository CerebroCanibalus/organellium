// [DELTA] (2026-10-27) CARVERS/G1 - enumeracion de carveEllipsoid en GPU.
//
// Un work-item por CHUNK: recorre SUS elipsoides en orden (el orden manda: mascara + ultimo gana)
// y escribe las posiciones en su slot de salida. El RNG NO esta aqui: vive en la caminata de CPU,
// asi que no hay nada que pueda divergir por un sorteo distinto.
//
// FP64 obligatorio: vanilla calcula en double y el skip compara con 1.0 exacto. Los cores de la
// casa ya usan fp64 (ImprovedNoise bit-exacto).
//
// Esta funcion es ESPEJO de CarveGraph.enumerar: cualquier cambio va en los dos sitios o la
// paridad se rompe.

inline long org_pack(int x, int y, int z) {
    // BlockPos.asLong: x(26) | z(26) | y(12)
    return ((((long) x) & 0x3FFFFFFL) << 38)
         | ((((long) z) & 0x3FFFFFFL) << 12)
         | (((long) y) & 0xFFFL);
}

__kernel void carve(__global const double *elip,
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
        const int b = e * 6;
        const double ex = elip[b];
        const double ey = elip[b + 1];
        const double ez = elip[b + 2];
        const double rx = elip[b + 3];
        const double rz = elip[b + 4];
        const double piso = elip[b + 5];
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
                if (d3 * d3 + d4 * d4 >= 1.0) {
                    continue;
                }
                for (int j3 = k1; j3 > i1; j3--) {
                    const double d5 = ((double) j3 - 0.5 - ey) / rz;
                    if (d5 <= piso || d3 * d3 + d5 * d5 + d4 * d4 >= 1.0) {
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

    outCount[c] = n; // si n > cap el host lo detecta y cae a CPU para ESE chunk (x_x)
}