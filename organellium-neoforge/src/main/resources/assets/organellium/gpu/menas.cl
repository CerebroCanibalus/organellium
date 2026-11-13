// [DELTA] (2026-11-13) - Module: neoforge
//
// FASE 2 DE LAS MENAS, ADAPTADA: una ESFERA por work-item, no una VENA.
//
// POR QUE ESTE KERNEL NO ES LA TRANSCRIPCION ANTERIOR: transcribir `doPlace` tal cual mete en UN
// work-item la cadena de 64 sub-esferas (46.000 iteraciones de caja para ~700 celdas) y deja la
// unica dimension paralela en las VENAS, que son 112 por chunk y van de 5 en 5 por el orden. Medido:
// 29 us/vena SATURADA, o sea el mismo throughput que UN nucleo de CPU, y 7x mas lento que los 8
// hilos de worldgen. ADR-0023 dice "no copia el motor, ADAPTA el problema a la forma que la GPU
// sabe hacer"; esto es eso.
//
// QUE SE DESERIALIZA, y por que se puede:
//
//   1. LA PODA NO HACE FALTA. Su unica funcion es marcar la esfera CONTENIDA entera en otra
//      (`dr*dr > dist2` con dr > 0), y una esfera contenida no aporta NI UNA celda a la union.
//      Sin poda la union de celdas es IDENTICA; lo unico que aparece son celdas repetidas en la
//      interseccion de dos esferas, y una celda repetida la rechaza el predicado de la CPU (ya
//      esta escrita con el estado objetivo, que no esta en el tag) o es un no-op.
//      => fuera la O(size^2) y fuera la dependencia entre esferas.
//
//   2. EL PRNG SI ES SERIAL, y se queda en UN lane (los 64 nextDouble de la vena). Son ~200 ns:
//      no es el trabajo, y es lo unico que NO se puede datificar sin cambiar el generador.
//
//   3. CADA ESFERA ESCRIBE DONDE QUIERE, con `atomic_add` sobre el contador de su vena. El orden
//      dentro de la vena deja de existir (antes lo imponia el BitSet) y no hace falta.
//
// FORMA DEL DESPACHO: un WORK-GROUP por vena, 64 lanes, `__local` compartido para los radios.
// 5 venas por despacho pasan de 5 lanes a 320, y el trabajo por lane baja de 46.000 iteraciones a
// las 729 de UNA esfera. Esa es la diferencia entre usar el 0,4 % de una SM y usar la tarjeta.
//
// PARAMS (ints, PASO_I por vena):
//   [0] xMin [1] yMin [2] zMin [3] xSpan [4] ySpan [5] size [6] base [7] cap
// PARAMS (doubles, 6 por vena): d0 d1 d2 d3 d4 d5   (los centros que calculo la cabecera)
// PARAMS (longs, 2 por vena):   seedLo seedHi       (estado del PRNG YA pasada la cabecera)
//
// SALIDA: 4 ints por celda (x, y, z, vena) y, DETRAS, dos ints por vena:
//   [baseCuentas + 2v]     celdas emitidas
//   [baseCuentas + 2v + 1] bandera de desborde (0 = bien, != 0 = la vena va a la CPU)
// Todo en el MISMO buffer para que la CPU lo traiga en UNA lectura.
//
// METAS: [0] celdas emitidas (suma)  [1] venas declinadas  [2] reservado  [3] canario

#define MENA_SIZE_MAX 64
/** Lanes por work-group: uno por esfera. size <= 64 por contrato. (o_-) */
#define MENA_LSIZE 64
/** Bits del mapa de celdas vistas: 296 uints. Para size=64 son 26*14*26 = 9464. (o_-) */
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
 * El multiplicador de vanilla es el float 1.110223E-16, que redondea EXACTAMENTE a 2^-53.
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

__kernel __attribute__((reqd_work_group_size(MENA_LSIZE, 1, 1)))
// [DELTA] (2026-11-13) UN SOLO BUFFER DE PARAMETROS. Eran TRES escrituras al device por despacho
// (ints, doubles, longs) y en WDDM cada una cuesta ~30-50 us: con 9,4 despachos por chunk eso es
// medio milisegundo por chunk de puro ioctl. Ahora van las tres en un bloque y se escribe UNA vez.
// Los offsets llegan como escalares porque alinear un `double*` dentro de un `uchar*` hay que
// hacerlo a mano. (x_x)
void menas(__global uchar* params,
           int offD,
           int offL,
           __global int* salida,
           int n,
           int baseCuentas,
           int mundoMinY,
           int mundoMaxY,
           __global float* sintab,
           __global int* metas) {
    int v = (int) get_group_id(0);
    int lane = (int) get_local_id(0);
    if (v >= n) {
        return;
    }

    // [DELTA] Las tres vistas del mismo bloque. Las alineaciones las garantiza la CPU: el tramo de
    // ints es n*32 B (multiplo de 8) y el de doubles empieza en n*80 B. (o_-)
    __global int* paramsI = (__global int*) params;
    __global double* paramsD = (__global double*) (params + offD);
    __global long* paramsL = (__global long*) (params + offL);

    int b = v * 8;
    int xMin = paramsI[b + 0];
    int yMin = paramsI[b + 1];
    int zMin = paramsI[b + 2];
    int xSpan = paramsI[b + 3];
    int ySpan = paramsI[b + 4];
    int size = paramsI[b + 5];
    int base = paramsI[b + 6];
    int cap = paramsI[b + 7];

    if (lane == 0) {
        salida[baseCuentas + v * 2] = 0;
        salida[baseCuentas + v * 2 + 1] = 0;
        metas[3] = 77;
    }

    // [DELTA] La vena que no cabe se declina SIN trabajar: el contrato con la CPU es la bandera. (o_-)
    if (size <= 0 || size > MENA_SIZE_MAX) {
        if (lane == 0) {
            salida[baseCuentas + v * 2 + 1] = 1;
            atomic_inc(&metas[1]);
        }
        return;
    }

    // [DELTA] 2 KB por work-group, COMPARTIDOS por los 64 lanes: los centros y radios de la vena.
    // En `__private` (como antes) eran 2 KB POR WORK-ITEM, que no caben en registros y desbordan a
    // memoria local; en `__local` caben y son rapidos. (^o^)
    __local double a[MENA_LSIZE * 4];
    // [DELTA] (2026-11-13) EL MAPA DE CELDAS VISTAS, EN `__local` Y COMPARTIDO. Sin poda, las
    // esferas de una vena se solapan mucho (la misma celda la emiten ~35 esferas) y la vena
    // pasaba de 700 celdas utiles a ~24.000 emitidas: eso mata a la CPU que aplica. Con el mapa
    // compartido cada celda se emite UNA vez y el coste es de 1,2 KB por WORK-GROUP (antes eran
    // 1,2 KB por work-item, en `__private`, y desbordaba a memoria local). (^o^)
    __local uint bits[MENA_BITS / 32];
    for (int i = lane; i < MENA_BITS / 32; i += MENA_LSIZE) {
        bits[i] = 0u;
    }

    if (lane == 0) {
        int d = v * 6;
        double x0 = paramsD[d + 0];
        double x1 = paramsD[d + 1];
        double z0 = paramsD[d + 2];
        double z1 = paramsD[d + 3];
        double y0 = paramsD[d + 4];
        double y1 = paramsD[d + 5];
        ulong lo = (ulong) paramsL[v * 2 + 0];
        ulong hi = (ulong) paramsL[v * 2 + 1];
        // [DELTA] Los `size` sorteos del walk, EN ORDEN y en un solo lane: es lo unico serial que
        // queda y son ~200 ns. (o_-)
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
    }
    barrier(CLK_LOCAL_MEM_FENCE);

    // [DELTA] A partir de aqui cada lane es UNA esfera y no depende de nadie: la poda desaparecio
    // porque solo quitaba esferas contenidas, y una esfera contenida no aporta celdas a la union.
    if (lane >= size) {
        return;
    }
    double rad = a[lane * 4 + 3];
    if (rad <= 0.0) {
        return;
    }
    double cx = a[lane * 4 + 0];
    double cy = a[lane * 4 + 1];
    double cz = a[lane * 4 + 2];

    // [DELTA] UNA division por esfera en vez de una por CELDA (vanilla divide cada coordenada por
    // `rad` en el bucle mas interno). El cociente cambia de redondeo en 1 ulp como mucho. (o_-)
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
                // [DELTA] `atomic_or` sobre el mapa compartido: si el bit ya estaba, otro lane la
                // emitio y esta se descarta. Es la deduplicacion que daba el BitSet serial, ahora
                // entre 64 lanes. (^o^)
                int idx = (x - xMin) + (y - yMin) * xSpan + (z - zMin) * xSpan * ySpan;
                if (idx < 0 || idx >= MENA_BITS) {
                    continue;
                }
                uint m = 1u << (uint) (idx & 31);
                if ((atomic_or(&bits[idx >> 5], m) & m) != 0u) {
                    continue;
                }
                // [DELTA] El carril se pide con `atomic_add`: los lanes escriben en el orden que
                // quieran y el orden da igual (discard == 0, sin lecturas entre celdas). (o_-)
                int off = atomic_add(&salida[baseCuentas + v * 2], 1);
                if (off >= cap) {
                    // [DELTA] Desborde del carril: se marca la vena y la CPU la recalcula. Nunca
                    // se trunca en silencio.
                    salida[baseCuentas + v * 2 + 1] = 1;
                    return;
                }
                int o = base + off * 4;
                salida[o + 0] = x;
                salida[o + 1] = y;
                salida[o + 2] = z;
                salida[o + 3] = v;
            }
        }
    }
}
