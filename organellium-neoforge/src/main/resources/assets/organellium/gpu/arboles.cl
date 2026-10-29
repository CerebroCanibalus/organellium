// [DELTA] (2026-10-28) - Module: neoforge
//
// B1 DEL PLAN: KERNEL DEL GENERADOR DE ARBOLES.
//
// Es la traduccion EXACTA de `ArbolGenerador` (Java): mismo splitmix64, misma altura, mismo tronco,
// misma copa con desvio y mismo recorte por margen. La puerta es `difs=0` contra el oraculo CPU,
// igual que `EstructurasLcg` (n=1024 registrosCpu=N registrosGpu=N). NO se compara contra vanilla:
// el arbol es nuestro por decision de diseno (L11-L12).
//
// UNIDADES: una por ARBOL (no por bloque). El arbol es una funcion pura de (semilla, base, tipo), asi
// que cada work-item es independiente y no hay orden que respetar. Es L14 al pie de la letra: lo que
// se paraleliza es la CANTIDAD de rayos, no el trabajo de uno.
//
// SALIDA: 4 ints por bloque (x, y, z, estado). Sin empaquetar: en VRAM el long no aporta nada y
// empaquetar introduce una fuente de error que ya nos costo una vez (Y negativa).
//
// PARAMS: 18 ints por arbol (semilla en 2 palabras):
//   [0] semillaHi [1] semillaLo [2] baseX [3] baseY [4] baseZ
//   [5] alturaMin [6] alturaMax [7] radioCopa [8] copaDesde
//   [9] idTronco  [10] idHoja
//   [11] minX [12] minY [13] minZ [14] maxX [15] maxY [16] maxZ [17] reservado
//
// CONTADOR: [0] bloques escritos, [1] descartes (desborde). Los descartes se publican: una perdida
// silenciosa es peor que un fallo. (x_x)

// splitmix64: identico al de Java. En OpenCL `ulong` envuelve con definicion (no es UB).
inline ulong mezclar(ulong z) {
    z += 0x9E3779B97F4A7C15UL;
    z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9UL;
    z = (z ^ (z >> 27)) * 0x94D049BB133111EBUL;
    return z ^ (z >> 31);
}

inline ulong sortear(ulong semilla, int i) {
    return mezclar(semilla + 0x9E3779B97F4A7C15UL * ((ulong) i + 1UL));
}

// Entero en [0, n). Mismo calculo que Java: floorMod sobre el long sin signo desplazado.
inline int entero(ulong semilla, int i, int n) {
    if (n <= 0) {
        return 0;
    }
    ulong v = sortear(semilla, i) >> 1;
    return (int) (v % (ulong) n);
}

inline void poner(__global int* salida, __global int* contador, int k, int maxTotal,
                  int x, int y, int z, int estado,
                  int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) {
        atomic_inc(&contador[2]); // recortado por frontera: se CUENTA
        return;
    }
    int idx = atomic_inc(&contador[0]);
    if (idx >= maxTotal) {
        atomic_inc(&contador[1]);  // desborde del buffer: se CUENTA
        return;
    }
    __global int* dst = salida + (idx * 4);
    dst[0] = x;
    dst[1] = y;
    dst[2] = z;
    dst[3] = estado;
}

__kernel void arboles(__global const int* params,
                      const int n,
                      __global int* salida,
                      __global int* contador,
                      const int maxTotal) {
    int i = (int) get_global_id(0);
    if (i >= n) {
        return;
    }
    __global const int* p = params + (i * 18);

    ulong semilla = (((ulong) (uint) p[0]) << 32) | ((ulong) (uint) p[1]);
    int baseX = p[2];
    int baseY = p[3];
    int baseZ = p[4];
    int alturaMin = p[5];
    int alturaMax = p[6];
    int radioCopa = p[7];
    int copaDesde = p[8];
    int idTronco = p[9];
    int idHoja = p[10];
    int minX = p[11];
    int minY = p[12];
    int minZ = p[13];
    int maxX = p[14];
    int maxY = p[15];
    int maxZ = p[16];

    int alto = alturaMin + entero(semilla, 0, max(1, alturaMax - alturaMin + 1));

    // --- TRONCO ---
    for (int dy = 0; dy < alto; dy++) {
        poner(salida, contador, 0, maxTotal, baseX, baseY + dy, baseZ, idTronco,
              minX, minY, minZ, maxX, maxY, maxZ);
    }

    // --- COPA: mismo desvio, mismo radio, mismas esquinas quitadas ---
    int desde = max(0, copaDesde);
    int r0 = max(1, radioCopa);
    int desvioX = entero(semilla, 1, 3) - 1;
    int desvioZ = entero(semilla, 2, 3) - 1;
    int extraCopa = entero(semilla, 3, 2);

    for (int dy = desde; dy <= alto; dy++) {
        int r = r0 + ((dy == desde) ? extraCopa : 0) - (dy - desde) / 2;
        if (r < 0) {
            break;
        }
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (abs(dx) == r && abs(dz) == r) {
                    continue; // esquinas fuera: copa redondeada, no cubo
                }
                poner(salida, contador, 0, maxTotal,
                      baseX + dx + desvioX, baseY + dy, baseZ + dz + desvioZ, idHoja,
                      minX, minY, minZ, maxX, maxY, maxZ);
            }
        }
    }
}