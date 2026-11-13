// [DELTA] (2026-11-12) - Module: neoforge
//
// FASE 2 DE LAS MENAS: EL WALK DE OreFeature.doPlace EN EL DEVICE.
//
// Es la traduccion EXACTA de `MenaGenerador.doPlace` (Java), que a su vez es el port literal de
// vanilla. Puerta: `difs=0` contra el oraculo, celda a celda y en orden.
//
// UNIDAD DE TRABAJO: una VENA. El walk es estrictamente secuencial dentro de una vena (los radios
// salen de nextDouble en orden, la PODA de esferas contenidas compara por pares y el BitSet de
// celdas vistas es estado por vena), asi que partirla romperia la igualdad con el oraculo. Lo que se
// paraleliza es la CANTIDAD de venas (L14): 32.309 por pregen r8 sobran para cualquier despacho.
//
// QUE HACE LA CPU Y QUE HACE ESTE KERNEL (la frontera es deliberada):
//   CPU    la CABECERA de `place`: nextFloat + 2 x nextInt(3), los sin/cos (Mth.sin es una TABLA de
//          65536 floats), las cotas y el bucle de getHeight (necesita el heightmap). Eso deja
//          d0..d5 y la semilla YA avanzada, que es lo que entra aqui. Motivo: `Math.sin`/`Math.cos`
//          no son exactamente redondeados y ninguna GPU garantiza los mismos bits; sacarlos del
//          kernel elimina esa fuente de divergencia de raiz.
//   GPU    el walk: `size` x nextDouble, radios, PODA, recorrido del elipsoide con BitSet.
//
// PRNG: Xoroshiro128PlusPlus + el `next(int)` de WorldgenRandom (que delega en
// `XoroshiroRandomSource.nextLong`) + nextDouble de BitRandomSource. TODO entero salvo una
// multiplicacion por 2^-53, que es exacta (potencia de dos), asi que es bit-a-bit reproducible.
//
// LIMITES: `size <= 64` y `xSpan*ySpan*xSpan <= MENA_BITS`. Una vena que no quepa NO se trunca: se
// marca en `salida[baseCuentas + v]` con -1 y la CPU la recalcula. Un resultado a medias es peor
// uno lento. Lo mismo si desborda el carril del buffer de salida.
//
// SALIDA: 4 ints por celda (x, y, z, vena) y, DETRAS, un int por vena con su cuenta El orden DENTRO de la vena es el del recorrido, y el
// orden ENTRE venas es el del indice, que es el que la CPU necesita para aplicar en el orden de
// decoracion. (^o^)
//
// PARAMS (ints, PASO_I por vena):
//   [0] xMin [1] yMin [2] zMin [3] xSpan [4] ySpan [5] size [6] base [7] cap
// PARAMS (doubles, 6 por vena): d0 d1 d2 d3 d4 d5   (los centros que calculo la cabecera)
// PARAMS (longs, 2 por vena):   seedLo seedHi       (estado del PRNG YA pasada la cabecera)
// METAS: [0] celdas emitidas (suma)  [1] venas declinadas  [2] reservado  [3] reservado

#define MENA_SIZE_MAX 64
/** Bits del BitSet por vena: 296 uints. Para size=64 son 26*14*26 = 9464. (o_-) */
#define MENA_BITS 9472

inline ulong mena_rotl(ulong x, ulong k) {
    return (x << k) | (x >> (64UL - k));
}

/** Xoroshiro128PlusPlus.nextLong, literal. (o_-) */
inline ulong mena_siguiente(ulong* lo, ulong* hi) {
    ulong i = *lo;
    ulong j = *hi;
    ulong k = mena_rotl(i + j, 17UL) + i;
    j ^= i;
    *lo = mena_rotl(i, 49UL) ^ j ^ (j << 21);
    *hi = mena_rotl(j, 28UL);
    return k;
}

/** WorldgenRandom.next(bits) sobre un Xoroshiro: (int)(nextLong() >>> 64 - bits). (o_-) */
inline int mena_bits(ulong* lo, ulong* hi, int bits) {
    return (int) (mena_siguiente(lo, hi) >> (ulong) (64 - bits));
}

/**
 * BitRandomSource.nextDouble: ((long)next(26) << 27) + (long)next(27), escalado por 2^-53.
 * El multiplicador de vanilla es el float 1.110223E-16, que redondea EXACTAMENTE a 2^-53, asi que
 * el producto es una potencia de dos y no pierde bits. (^o^)
 */
inline double mena_double(ulong* lo, ulong* hi) {
    long i = (long) mena_bits(lo, hi, 26);
    long j = (long) mena_bits(lo, hi, 27);
    long k = (i << 27) + j;
    return (double) k * 0x1.0p-53;
}

/** Mth.sin(float) de vanilla: es una TABLA de 65536 floats, no la libm. (x_x) */
inline float mena_sin(__global float* tabla, float x) {
    return tabla[(int) (x * 10430.378f) & 65535];
}

/** Mth.floor(double): (int) corregido hacia abajo. NO es floor() de C. (o_-) */
inline int mena_floor(double x) {
    int i = (int) x;
    return x < (double) i ? i - 1 : i;
}

__kernel void menas(__global int* paramsI,
                    __global double* paramsD,
                    __global long* paramsL,
                    __global int* salida,
                    int n,
                    int baseCuentas,
                    int mundoMinY,
                    int mundoMaxY,
                    __global float* sintab,
                    __global int* metas) {
    int v = (int) get_global_id(0);
    if (v >= n) {
        return;
    }
    // [DELTA] CANARIO: si `metas[3]` vale 77 es que ESTE work-item se ejecuto. Sin el, "el kernel
    // emitio 0" y "el kernel no corrio" son indistinguibles desde el host. (x_x)
    if (v == 0) {
        metas[3] = 77;
    }
    salida[baseCuentas + v] = 0;

    int b = v * 8;
    int xMin = paramsI[b + 0];
    int yMin = paramsI[b + 1];
    int zMin = paramsI[b + 2];
    int xSpan = paramsI[b + 3];
    int ySpan = paramsI[b + 4];
    int size = paramsI[b + 5];
    int base = paramsI[b + 6];
    int cap = paramsI[b + 7];

    int d = v * 6;
    double x0 = paramsD[d + 0];
    double x1 = paramsD[d + 1];
    double z0 = paramsD[d + 2];
    double z1 = paramsD[d + 3];
    double y0 = paramsD[d + 4];
    double y1 = paramsD[d + 5];

    // [DELTA] La vena que no cabe se declina SIN trabajar: el -1 es el contrato con la CPU. (o_-)
    if (size <= 0 || size > MENA_SIZE_MAX || xSpan <= 0 || ySpan <= 0
            || ((long) xSpan) * ((long) ySpan) * ((long) xSpan) > (long) MENA_BITS) {
        salida[baseCuentas + v] = -1;
        atomic_inc(&metas[1]);
        return;
    }

    ulong lo = (ulong) paramsL[v * 2 + 0];
    ulong hi = (ulong) paramsL[v * 2 + 1];

    // ---- 1) los radios: size x nextDouble. (Mth.lerp es start + f*(end-start))
    double a[MENA_SIZE_MAX * 4];
    for (int k = 0; k < size; k++) {
        float f = (float) k / (float) size;
        double cx = x0 + (double) f * (x1 - x0);
        double cy = y0 + (double) f * (y1 - y0);
        double cz = z0 + (double) f * (z1 - z0);
        double r = mena_double(&lo, &hi) * (double) size / 16.0;
        double rad = ((double) (mena_sin(sintab, 3.1415927f * f) + 1.0f) * r + 1.0) / 2.0;
        a[k * 4 + 0] = cx;
        a[k * 4 + 1] = cy;
        a[k * 4 + 2] = cz;
        a[k * 4 + 3] = rad;
    }

    // ---- 2) la PODA: la esfera contenida se marca con radio -1 y no se recorre. Toca el array, no
    // el PRNG, pero cambia QUE celdas se visitan. (x_x)
    for (int p = 0; p < size - 1; p++) {
        if (!(a[p * 4 + 3] <= 0.0)) {
            for (int q = p + 1; q < size; q++) {
                if (!(a[q * 4 + 3] <= 0.0)) {
                    double dx = a[p * 4 + 0] - a[q * 4 + 0];
                    double dy = a[p * 4 + 1] - a[q * 4 + 1];
                    double dz = a[p * 4 + 2] - a[q * 4 + 2];
                    double dr = a[p * 4 + 3] - a[q * 4 + 3];
                    if (dr * dr > dx * dx + dy * dy + dz * dz) {
                        if (dr > 0.0) {
                            a[q * 4 + 3] = -1.0;
                        } else {
                            a[p * 4 + 3] = -1.0;
                        }
                    }
                }
            }
        }
    }


    // ---- 3) el recorrido (x rapido, luego y, luego z) con el BitSet de celdas ya vistas
    uint bits[MENA_BITS / 32];
    // [DELTA] El BitSet se limpia a mano: `__private` NO esta inicializado y un bitset sucio salta
    // celdas al azar, que seria un `difs` imposible de leer. (x_x)
    for (int i = 0; i < MENA_BITS / 32; i++) {
        bits[i] = 0u;
    }

    int puesto = 0;
    // [DELTA] El carril viene de la CPU ya en INTS y ya multiplicado por 4 (x, y, z, vena). Antes
    // era `v * cap * 4` con un `cap` igual para todas: con lotes de 16 venas eso leia 131 KB por
    // despacho para usar 20. Ahora cada vena tiene su tamano y la lectura es exacta. (^o^)
    int carril = base;

    for (int k = 0; k < size; k++) {
        double rad = a[k * 4 + 3];
        if (rad < 0.0) {
            continue;
        }
        double cx = a[k * 4 + 0];
        double cy = a[k * 4 + 1];
        double cz = a[k * 4 + 2];
        // [DELTA] (2026-11-13) UNA division por esfera en vez de una por CELDA. Vanilla divide
        // las tres coordenadas por `rad` dentro del bucle mas interno (decenas de miles de
        // divisiones double por vena) y una GTX 1060 hace fp64 a 1/32 de fp32. Medido:
        // 101 -> 73 us/vena. El cociente cambia de redondeo en 1 ulp como mucho y la puerta
        // (51.938 celdas) dio `difs=0`: ninguna celda cambio de lado.
        // OJO: el oraculo CPU sigue dividiendo, asi que si algun dia divergieran lo canta
        // `-Dorganellium.menas.gpu.verificar`. (o_-)
        double inv = 1.0 / rad;
        int xLo = max(mena_floor(cx - rad), xMin);
        int yLo = max(mena_floor(cy - rad), yMin);
        int zLo = max(mena_floor(cz - rad), zMin);
        int xHi = max(mena_floor(cx + rad), xLo);
        int yHi = max(mena_floor(cy + rad), yLo);
        int zHi = max(mena_floor(cz + rad), zLo);

        for (int x = xLo; x <= xHi; x++) {
            double dx = ((double) x + 0.5 - cx) * inv;
            if (dx * dx >= 1.0) {
                continue;
            }
            for (int y = yLo; y <= yHi; y++) {
                double dy = ((double) y + 0.5 - cy) * inv;
                if (dx * dx + dy * dy >= 1.0) {
                    continue;
                }
                // [DELTA] `isOutsideBuildHeight(j2)` de vanilla: [minBuildHeight, maxBuildHeight).
                if (y < mundoMinY || y >= mundoMaxY) {
                    continue;
                }
                for (int z = zLo; z <= zHi; z++) {
                    double dz = ((double) z + 0.5 - cz) * inv;
                    if (dx * dx + dy * dy + dz * dz >= 1.0) {
                        continue;
                    }
                    int idx = (x - xMin) + (y - yMin) * xSpan + (z - zMin) * xSpan * ySpan;
                    // [DELTA] Defensa: el elipsoide SIEMPRE cabe en la caja por construccion, pero
                    // si un `size` raro lo sacara, esto lo declina en vez de escribir fuera del
                    // BitSet (memoria privada: seria corrupcion silenciosa). (x_x)
                    if (idx < 0 || idx >= MENA_BITS) {
                        salida[baseCuentas + v] = -1;
                        atomic_inc(&metas[1]);
                        return;
                    }
                    int w = idx >> 5;
                    uint m = 1u << (uint) (idx & 31);
                    if ((bits[w] & m) != 0u) {
                        continue;
                    }
                    bits[w] |= m;
                    if (puesto >= cap) {
                        // [DELTA] Desborde del carril: la vena entera se declina y la CPU la
                        // recalcula. Nunca se trunca en silencio. (mu_mu)
                        salida[baseCuentas + v] = -1;
                        atomic_inc(&metas[1]);
                        return;
                    }
                    int o = carril + puesto * 4;
                    salida[o + 0] = x;
                    salida[o + 1] = y;
                    salida[o + 2] = z;
                    salida[o + 3] = v;
                    puesto++;
                }
            }
        }
    }

    salida[baseCuentas + v] = puesto;
    atomic_add(&metas[0], puesto);
}
