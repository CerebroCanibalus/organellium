// [DELTA] (2026-10-28) - Module: neoforge
//
// B1 DEL PLAN: KERNEL DEL GENERADOR DE ARBOLES.
//
// Es la traduccion EXACTA de `ArbolGenerador` (Java): mismo splitmix64, misma altura, mismo tronco,
// misma copa con desvio y mismo recorte por margen. Puerta: `difs=0` contra el oraculo CPU.
//
// UNIDADES: una por ARBOL. El arbol es funcion pura de (semilla, base, tipo), asi que cada work-item
// es independiente y no hay orden que respetar (L14: lo que se paraleliza es la CANTIDAD, no el
// trabajo de uno).
//
// SALIDA: 5 ints por bloque: (x, y, z, estado, DUENO).
//   - DUENO es el indice de la peticion. Antes la CPU reasignaba cada bloque a su arbol recorriendo
//     TODAS las peticiones: con 1.024 arboles y 65.920 bloques eran ~67 M iteraciones. El kernel lo
//     sabe gratis. (x_x)
//   - Sin empaquetar en long: en VRAM no aporta y empaquetar ya nos costo un error con Y negativa.
//
// DESBORDE: cada arbol lleva su CONTADOR propio (`cuenta[i]`). Si pasa de `maxPorArbol`, se marca
// `excedidos[i] = 1` y la CPU RECALCULA ESE arbol con el oraculo. Nunca se trunca en silencio: un
// arbol a medias es peor que un arbol lento. (mu_mu)
//
// PARAMS: 18 ints por arbol (semilla en 2 palabras):
//   [0] semillaHi [1] semillaLo [2] baseX [3] baseY [4] baseZ
//   [5] alturaMin [6] alturaMax [7] radioCopa [8] copaDesde
//   [9] idTronco  [10] idHoja
//   [11] minX [12] minY [13] minZ [14] maxX [15] maxY [16] maxZ [17] reservado
//
// METAS: un SOLO buffer con todo lo que la CPU necesita leer de vuelta.
//   [0] bloques escritos  [1] desbordes del buffer  [2] recortes por frontera  [3] reservado
//   [4 + i] bloques que escribio el arbol i (su contador de desborde)
// Antes eran DOS buffers y por tanto DOS lecturas por despacho; con 723 despachos, un comando
// menos por despacho es medio milisegundo por lote. (o_-)

inline ulong mezclar(ulong z) {
    z += 0x9E3779B97F4A7C15UL;
    z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9UL;
    z = (z ^ (z >> 27)) * 0x94D049BB133111EBUL;
    return z ^ (z >> 31);
}

inline ulong sortear(ulong semilla, int i) {
    return mezclar(semilla + 0x9E3779B97F4A7C15UL * ((ulong) i + 1UL));
}

inline int entero(ulong semilla, int i, int n) {
    if (n <= 0) {
        return 0;
    }
    ulong v = sortear(semilla, i) >> 1;
    return (int) (v % (ulong) n);
}

inline void poner(__global int* salida, __global int* metas,
                  int yo, int maxTotal, int maxPorArbol,
                  int x, int y, int z, int estado,
                  int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
    if (x < minX || x > maxX || y < minY || y > maxY || z < minZ || z > maxZ) {
        atomic_inc(&metas[2]); // recorte por frontera: se CUENTA
        return;
    }
    int mio = atomic_inc(&metas[yo + 4]) + 1;
    if (mio > maxPorArbol) {
        return; // el dueno se marca fuera del kernel; aqui solo se deja de escribir
    }
    int idx = atomic_inc(&metas[0]);
    if (idx >= maxTotal) {
        atomic_inc(&metas[1]); // desborde global: la CPU recalculadora lo vera
        return;
    }
    __global int* dst = salida + (idx * 5);
    dst[0] = x;
    dst[1] = y;
    dst[2] = z;
    dst[3] = estado;
    dst[4] = yo;
}

__kernel void arboles(__global const int* params,
                      const int n,
                      __global int* salida,
                      __global int* metas,
                      const int maxTotal,
                      const int maxPorArbol) {
    int i = (int) get_global_id(0);
    if (i >= n) {
        return;
    }
    // EL CONTADOR DE ESTE ARBOL SE PONE A CERO AQUI: en OpenCL el contenido de un buffer recien
    // creado es INDEFINIDO, y sin esto el arbol "desbordaba" desde el primer bloque (medido: 68
    // arboles recalculados en CPU con copa de radio 2, donde ninguno pasa de ~40 bloques). Cada
    // work-item es dueno de SU casilla, asi que escribirlo aqui no necesita atomico ni barrera. (x_x)
    metas[i + 4] = 0;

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
        poner(salida, metas, i, maxTotal, maxPorArbol, baseX, baseY + dy, baseZ, idTronco,
              minX, minY, minZ, maxX, maxY, maxZ);
    }

    // --- COPA ---
    int desde = max(0, copaDesde);
    int r0 = max(1, radioCopa);
    int desvioX = entero(semilla, 1, 3) - 1;
    int desvioZ = entero(semilla, 2, 3) - 1;
    int extraCopa = entero(semilla, 3, 2);

    for (int dy = desde; dy <= alto; dy++) {
        // La copa CRECE hacia arriba: antes decrecia y se veia como un disco invertido sobre el tronco.
        // Tiene que coincidir EXACTAMENTE con ArbolGenerador o difs=0 se rompe. (x_x)
        int r = r0 - (alto - dy) / 2 + ((dy == alto) ? extraCopa : 0);
        // [DELTA] (2026-10-30) `continue`, no `break`: las capas de radio negativo son las BAJAS
        // (la copa crece hacia arriba) => con `break` un arbol de copa pequena perdia la copa entera.
        // Ver ArbolGenerador.java para el numero medido. (x_x)
        if (r < 0) {
            continue;
        }
        for (int dx = -r; dx <= r; dx++) {
            for (int dz = -r; dz <= r; dz++) {
                if (abs(dx) == r && abs(dz) == r) {
                    continue; // esquinas fuera: copa redondeada, no cubo
                }
                poner(salida, metas, i, maxTotal, maxPorArbol,
                      baseX + dx + desvioX, baseY + dy, baseZ + dz + desvioZ, idHoja,
                      minX, minY, minZ, maxX, maxY, maxZ);
            }
        }
    }
}