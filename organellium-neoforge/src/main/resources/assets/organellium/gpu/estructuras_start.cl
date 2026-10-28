// [DELTA] Campana "Lenin hoy" (2026-10-28)
//
// E2 - KERNEL DE START. Aritmetica entera pura: reproduce
//   RandomSpreadStructurePlacement.getPotentialStructureChunk
//   + StructurePlacement.applyAdditionalChunkRestrictions (reductor DEFAULT)
// con el LCG de 48 bits de LegacyRandomSource. Cero acceso al mundo, cero floats salvo
// el `nextFloat` del reductor de frecuencia.
//
// PARIDAD: es aritmetica entera. Cualquier diferencia contra el oraculo CPU es un bug,
// no una tolerancia. Un work-item por chunk de la reticula CON halo. (mu_mu)

#define MULT 25214903917UL
#define INC 11UL
#define MASK 281474976710655UL

#define SAL_GRID_X 341873128712UL
#define SAL_GRID_Z 132897987541UL

#define TIPO_LINEAL 1
#define TIPO_TRIANGULAR 2

#define P_TIPO 0
#define P_SPACING 1
#define P_SEPARATION 2
#define P_SPREAD 3
#define P_SALT 4
#define P_ESTRUCTURA 5
#define P_FREQ_BITS 6
#define P_ORIGEN 7
#define PASO 8

#define SENTINELA_Y (-2147483647 - 1)

// Math.floorDiv(a, b) con b > 0. (o_-)
static inline int floorDivPos(int a, int b) {
    int q = a / b;
    if (a % b != 0 && a < 0) {
        q--;
    }
    return q;
}

// LegacyRandomSource.setSeed
static inline ulong lcgSeed(ulong s) {
    return (s ^ MULT) & MASK;
}

// LegacyRandomSource.next(bits): los `bits` altos del estado de 48 bits
static inline uint lcgNext(ulong* st, uint bits) {
    *st = ((*st) * MULT + INC) & MASK;
    return (uint) ((*st) >> (48u - bits));
}

// BitRandomSource.nextInt(bound), incluido el rechazo y el OVERFLOW int32 del while
static inline int lcgNextInt(ulong* st, int bound) {
    if ((bound & (bound - 1)) == 0) {
        long m = (long) bound * (long) (int) lcgNext(st, 31u);
        return (int) (m >> 31);
    }
    int i;
    int j;
    for (;;) {
        i = (int) lcgNext(st, 31u);
        j = i % bound;
        // (i - j + bound - 1) < 0 en int32, sin UB: se mira el bit de signo del wrap
        uint suma = (uint) i - (uint) j + (uint) (bound - 1);
        if ((suma & 0x80000000u) == 0u) {
            return j;
        }
    }
}

// RandomSpreadType.evaluate
static inline int spread(ulong* st, int k, int lineal) {
    if (lineal == 1) {
        return lcgNextInt(st, k);
    }
    int a = lcgNextInt(st, k);
    int b = lcgNextInt(st, k);
    return (a + b) / 2;
}

__kernel void estructuras_start(
    __global const int* params,
    const int nSets,
    const long semilla,
    const int origenChunkX,
    const int origenChunkZ,
    const int lado,
    const int maxRegistros,
    __global int* salida,
    __global int* contador) {

    int id = (int) get_global_id(0);
    int total = lado * lado;
    if (id >= total) {
        return;
    }

    int lx = id % lado;
    int lz = id / lado;
    int cx = origenChunkX + lx;
    int cz = origenChunkZ + lz;

    for (int s = 0; s < nSets; s++) {
        int base = s * PASO;
        if (params[base + P_TIPO] != TIPO_LINEAL && params[base + P_TIPO] != TIPO_TRIANGULAR) {
            continue;
        }
        int spacing = params[base + P_SPACING];
        int separation = params[base + P_SEPARATION];
        int lineal = params[base + P_SPREAD];
        int salt = params[base + P_SALT];

        int gx = floorDivPos(cx, spacing);
        int gz = floorDivPos(cz, spacing);

        ulong estado = lcgSeed((ulong) ((long) gx) * SAL_GRID_X
                               + (ulong) ((long) gz) * SAL_GRID_Z
                               + (ulong) semilla
                               + (ulong) ((long) salt));

        int k = spacing - separation;
        int dx = spread(&estado, k, lineal);
        int dz = spread(&estado, k, lineal);

        if (gx * spacing + dx != cx || gz * spacing + dz != cz) {
            continue;
        }

        float frecuencia = as_float(params[base + P_FREQ_BITS]);
        if (frecuencia < 1.0f) {
            // probabilityReducer: ojo, vanilla mete salt en el slot de gridX y cz en el de salt
            ulong est2 = lcgSeed((ulong) ((long) salt) * SAL_GRID_X
                                 + (ulong) ((long) cx) * SAL_GRID_Z
                                 + (ulong) semilla
                                 + (ulong) ((long) cz));
            float f = (float) lcgNext(&est2, 24u) * 5.9604645E-8f;
            if (!(f < frecuencia)) {
                continue;
            }
        }

        int slot = atomic_inc(&contador[0]);
        if (slot < maxRegistros) {
            int o = slot * 4;
            salida[o] = id;
            salida[o + 1] = params[base + P_ESTRUCTURA];
            salida[o + 2] = SENTINELA_Y;
            salida[o + 3] = params[base + P_ORIGEN];
        } else {
            atomic_inc(&contador[1]);
        }
    }
}