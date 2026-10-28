// [DELTA] (2026-10-28) CARVERS/G1 - enumeracion de carveEllipsoid en GPU (cuevas Y canones).
//
// PRECISION CONMUTABLE (regla del proyecto: GPU en fp32). `REAL` se fija al compilar:
//   -DREAL=float  (default del host, organiza: `organellium.gpu.carvers.fp64=false`)
//   sin -D        -> double (marcha atras: `-Dorganellium.gpu.carvers.fp64=true`).
// POR QUE IMPORTA: en Pascal (GTX 1060) fp64 corre a 1/32 de fp32. El kernel medido en fp64 con
// el indice ya arreglado costaba 1.396 us/chunk; en float es una fraccion de eso.
// Los literales van por R(...) para que NO promocionen a double cuando REAL es float (16.0 es
// double en OpenCL C y arrastraria toda la expresion).
//
// UN WORK-ITEM POR ELIPSOIDE (landmine 22). Antes era uno por CHUNK con un bucle interno: con lote
// 1 el despacho tenia un solo work-item y la GPU trabajaba con un hilo (10,2 ms/chunk medidos).
// Ahora el indice global es el elipsoide y el chunk al que pertenece viene en `chunkDe`.
//
// ORDEN = MASCARA. La salida es un buffer PLANO y cada elipsoide escribe en su rango `off[e]`,
// asignado en el ORDEN GLOBAL de elipsoides (prefijo de offsets calculado por la pasada 0).
// Dentro del elipsoide el recorrido es el de vanilla: x ascendente, z ascendente, y DESCENDENTE.
// Concatenar por indice de elipsoide reproduce el orden que producia el bucle por chunk. (^o^)
//
// DOS PASADAS con el MISMO codigo (`escribir`): pasada 0 cuenta (cuenta[e] = n), pasada 1 escribe.
// Al ser la misma funcion, el conteo y la escritura no pueden divergir por construccion.
//
// Elipsoide = 8 reales: cx, cy, cz, rx(x/z), rz(y), piso, tipo, tunel.
//   tipo 0 (cueva): skip = dy <= piso || dx2+dy2+dz2 >= 1
//   tipo 1 (canon): skip = (dx2+dz2)*anchuras[tunel*genDepth + y-minY-1] + dy2/6 >= 1
// El test d3^2+d4^2 >= 1 es COMPARTIDO por los dos (WorldCarver L100).

#ifndef REAL
#define REAL double
#endif

#define R(x) ((REAL) (x))
#define CAMPOS 8

inline long org_pack(int x, int y, int z) {
    return ((((long) x) & 0x3FFFFFFL) << 38)
         | ((((long) z) & 0x3FFFFFFL) << 12)
         | (((long) y) & 0xFFFL);
}

__kernel void carve(__global const REAL *elip,
                    __global const REAL *anchuras,
                    __global const int *chunkDe,
                    __global const int *coords,
                    __global long *out,
                    __global int *cuenta,
                    __global const int *off,
                    const int cap,
                    const int minY,
                    const int genDepth,
                    const int escribir) {
    const int e = get_global_id(0);
    const int c = chunkDe[e];
    const int cx = coords[2 * c];
    const int cz = coords[2 * c + 1];
    const int minBlockX = cx << 4;
    const int minBlockZ = cz << 4;
    const REAL medioX = (REAL) minBlockX + R(8.0);
    const REAL medioZ = (REAL) minBlockZ + R(8.0);
    __global long *dst = out + (long) off[e];
    int n = 0;

    const int b = e * CAMPOS;
    const REAL ex = elip[b];
    const REAL ey = elip[b + 1];
    const REAL ez = elip[b + 2];
    const REAL rx = elip[b + 3];
    const REAL rz = elip[b + 4];
    const REAL piso = elip[b + 5];
    const int canon = elip[b + 6] == R(1.0);
    const int tunel = (int) elip[b + 7];
    const int base = canon ? tunel * genDepth : -1;
    const REAL d2 = R(16.0) + rx * R(2.0);
    if (fabs(ex - medioX) > d2 || fabs(ez - medioZ) > d2) {
        if (escribir == 0) {
            cuenta[e] = 0;
        }
        return;
    }
    const int k = max((int) floor(ex - rx) - minBlockX - 1, 0);
    const int l = min((int) floor(ex + rx) - minBlockX, 15);
    const int i1 = max((int) floor(ey - rz) - 1, minY + 1);
    const int k1 = min((int) floor(ey + rz) + 1, minY + genDepth - 8);
    const int l1 = max((int) floor(ez - rx) - minBlockZ - 1, 0);
    const int i2 = min((int) floor(ez + rx) - minBlockZ, 15);

    for (int j2 = k; j2 <= l; j2++) {
        const int x = minBlockX + j2;
        const REAL d3 = ((REAL) x + R(0.5) - ex) / rx;
        for (int l2 = l1; l2 <= i2; l2++) {
            const int z = minBlockZ + l2;
            const REAL d4 = ((REAL) z + R(0.5) - ez) / rx;
            const REAL horiz = d3 * d3 + d4 * d4;
            if (horiz >= R(1.0)) {
                continue;
            }
            for (int j3 = k1; j3 > i1; j3--) {
                const REAL d5 = ((REAL) j3 - R(0.5) - ey) / rz;
                int skip;
                if (canon) {
                    const int fila = j3 - minY - 1;
                    if (fila < 0 || fila >= genDepth || base < 0) {
                        continue;
                    }
                    skip = (horiz * anchuras[base + fila] + d5 * d5 / R(6.0)) >= R(1.0);
                } else {
                    skip = (d5 <= piso) || (horiz + d5 * d5 >= R(1.0));
                }
                if (skip) {
                    continue;
                }
                if (escribir != 0) {
                    if (n < cap) {
                        dst[n] = org_pack(x, j3, z);
                    }
                }
                n++;
            }
        }
    }

    if (escribir == 0) {
        cuenta[e] = n; // si n > cap el host lo detecta y cae a CPU para ESE lote (x_x)
    }
}