// [DELTA] (2026-10-28) LUZ/G1 - seeding de cielo columnar en GPU (ADR-0022 SS2 + ADR-0024).
//
// QUE RESUELVE. `SkyLightEngine.propagateLightSources` (y su version CPU de la casa,
// `SkyLightSeedingMixin`) hace, por seccion y por columna (rx,rz), exactamente dos cosas:
//   1. escribir nivel 15 en las celdas entre la altura de superficie (`src`) y el techo de la
//      seccion; el resto de la columna NO se toca (conserva sus nibbles),
//   2. marcar como fuente las celdas con `y == src` o `y < nMax` (nMax = mayor `src` de los 4
//      vecinos), que son las que el motor encola en la FIFO de aumento.
// Es DATA-PARALLEL PURO por columna: cada work-item resuelve UN byte de DataLayer (las dos celdas
// del par x = 2k / 2k+1), asi que NINGUNA escritura se solapa con otra y no hay atomicos (o_o).
//
// POR QUE SE DEVUELVE EL DATALAYER ENTERO. El volcado es por SECCION (memcpy de 2048 B), que es
// el patron G4 del ADR-0022. Devolver celdas sueltas obligaria al host a repetir el bucle que se
// quiere quitar de la CPU: el trabajo de escribir nibbles es justo el que se mueve aqui (^o^).
//
// ENTRADA `dl`: viene con los nibbles VIEJOS de la seccion (la CPU puede tener luz ya puesta).
// El kernel conserva lo que no siembra, igual que `raw[bi] & keepMask` del camino CPU. (mu_mu)
//
// PRECISION: el seeding es ENTERO (alturas y comparaciones con y). `REAL`/`R(...)` se mantienen
// por el contrato comun con `carve.cl` (se compila con `-DREAL=float`) y por si algun dia entra
// geometria con radio; hoy no hay una sola operacion real en el kernel. (o_-)
//
// DETERMINISMO: sin atomicos y con un duenio por byte de salida, dos corridas dan el mismo buffer
// byte a byte. El ORDEN de la FIFO no se decide aqui: lo reconstruye el host recorriendo
// (seccion desc, rz, rx, y desc), que es el orden de vanilla; este kernel solo dice QUE celdas
// llevan bandera. (o_O)
//
// INDICES (calculados por el host para no repetir divisiones por chunk dentro del bucle):
//   `fuentes`  -> 5 * 256 ints por chunk: [self][z-][z+][x-][x+] (mismo orden que el mixin)
//   `dl`       -> nSecMax * 2048 bytes por chunk; seccion `s` ocupa [s*2048, s*2048+2048)
//   `banderas` -> nSecMax * 4096 bytes por chunk; un byte POR CELDA con los 5 booleanos de
//                 `QueueEntry.increaseSkySourceInDirections` (0 = la celda no se encola)
//   `hay`      -> nSecMax bytes por chunk; 1 = la seccion lleva algun enqueue
// La seccion `s` de un chunk es la (seccionAlta - 1 - s): s = 0 es el TECHO, como vanilla.

#ifndef REAL
#define REAL double
#endif

#define R(x) ((REAL) (x))
#define CELDAS 256
#define BYTES_SECCION 2048
// Un byte por CELDA de la seccion (16^3 = 4096), no por byte de nibble: son dos cosas distintas
// y confundirlas es un desbordamiento silencioso de 2x (x_x)
#define BYTES_BANDERAS 4096
// work-items por seccion = bytes del DataLayer (un byte = dos celdas del mismo par x) (o_-)
#define ITEMS_SECCION 128

// Comparaciones enteras: el camino de la casa usa Math.max con 4 terminos. (o_-)
inline int org_max4(int a, int b, int c, int d) {
    int m = a;
    if (b > m) {
        m = b;
    }
    if (c > m) {
        m = c;
    }
    if (d > m) {
        m = d;
    }
    return m;
}

// Vecinos con el wrap de borde de vanilla (SkyLightEngine L321-324): rz==0 y rx==0 preguntan al
// chunk de z-1 / x-1 por su fila/columna 15; rz==15 y rx==15 al de z+1 / x+1 por la 0. (mu_mu)
inline int org_nZm(__global const int *f, int base, int celda, int rz, int rx) {
    return rz == 0 ? f[base + 256 + 240 + rx] : f[base + celda - 16];
}

inline int org_nZp(__global const int *f, int base, int celda, int rz, int rx) {
    return rz == 15 ? f[base + 512 + rx] : f[base + celda + 16];
}

inline int org_nXm(__global const int *f, int base, int celda, int rz, int rx) {
    return rx == 0 ? f[base + 768 + celda + 15] : f[base + celda - 1];
}

inline int org_nXp(__global const int *f, int base, int celda, int rz, int rx) {
    return rx == 15 ? f[base + 1024 + celda - 15] : f[base + celda + 1];
}

__kernel void sembrar(__global const int *fuentes,
                      __global uchar *dl,
                      __global uchar *banderas,
                      __global uchar *hay,
                      __global const int *nSecDe,
                      __global const int *altaDe,
                      const int nSecMax) {
    const int i = get_global_id(0);
    const int porChunk = nSecMax * ITEMS_SECCION;
    const int c = i / porChunk;
    const int resto = i - c * porChunk;
    const int s = resto / ITEMS_SECCION;
    const int kb = resto - s * ITEMS_SECCION;
    if (s >= nSecDe[c]) {
        return; // el lote tiene chunks con distinto numero de secciones: el hueco no trabaja (o_-)
    }

    const int rz = kb >> 3;
    const int par = kb & 7;
    const int celdaA = (rz << 4) + (par << 1);
    const int rx0 = par << 1;
    const int baseF = c * (5 * CELDAS);
    const int baseDl = (c * nSecMax + s) * BYTES_SECCION;
    const int baseBan = (c * nSecMax + s) * BYTES_BANDERAS;
    const int yAlta = (altaDe[c] - 1 - s) * 16;
    const int yTope = yAlta + 15;

    // Altura de superficie y rango de relleno de las DOS celdas que comparten byte. (o_o)
    int src[2];
    int desde[2];
    int nZm[2];
    int nZp[2];
    int nXm[2];
    int nXp[2];
    for (int t = 0; t < 2; t++) {
        const int celda = celdaA + t;
        const int rx = rx0 + t;
        src[t] = fuentes[baseF + celda];
        nZm[t] = org_nZm(fuentes, baseF, celda, rz, rx);
        nZp[t] = org_nZp(fuentes, baseF, celda, rz, rx);
        nXm[t] = org_nXm(fuentes, baseF, celda, rz, rx);
        nXp[t] = org_nXp(fuentes, baseF, celda, rz, rx);
        // `16` = esta celda no escribe nada en ESTA seccion (src por encima del techo) (x_x)
        desde[t] = (src[t] <= yTope) ? max(yAlta, src[t]) - yAlta : 16;
    }
    // OJO: no hay salida temprana. El bucle de abajo ya escribe las 32 banderas a cero cuando no
    // hay nada que sembrar, y es el UNICO sitio que las toca: dos sitios serian dos oportunidades
    // de dejar basura (se pago una vez). (x_x)

    const int biBase = baseDl + (rz << 3) + par;
    int hubo = 0;
    // y DESCENDENTE, como vanilla; el orden no hace falta para el resultado (un duenio por byte)
    // pero deja el kernel legible contra el fuente de referencia. (^o^)
    for (int relY = 15; relY >= 0; relY--) {
        const int y = yAlta + relY;
        const int bi = biBase + (relY << 7);
        const int toca = (relY >= desde[0] || relY >= desde[1]) ? 1 : 0;
        if (toca != 0) {
            const uchar viejo = dl[bi];
            const int n0 = relY >= desde[0] ? 15 : (viejo & 15);
            const int n1 = relY >= desde[1] ? 15 : ((viejo >> 4) & 15);
            // el nibble que no se siembra queda INTACTO (o_-)
            dl[bi] = (uchar) (n0 | (n1 << 4));
        }
        // NOTA: TODO byte de banderas de una seccion REAL lo escribe este bucle (tambien los
        // ceros). Asi el host no tiene que limpiar el buffer entre llamadas y no puede quedar
        // basura de la siembra anterior en una seccion sin fuentes. (mu_mu)
        int f0 = 0;
        int f1 = 0;
        for (int t = 0; t < 2; t++) {
            int fl = 0;
            if (relY >= desde[t]) {
                // Condicion de enqueue de vanilla: la celda es fuente o esta por debajo de
                // algun vecino mas alto. (mu_mu)
                const int nMax = org_max4(nZm[t], nZp[t], nXm[t], nXp[t]);
                if (y == src[t] || y < nMax) {
                    if (y == src[t]) {
                        fl |= 1; // down
                    }
                    if (y < nZm[t]) {
                        fl |= 2; // north (z-)
                    }
                    if (y < nZp[t]) {
                        fl |= 4; // south (z+)
                    }
                    if (y < nXm[t]) {
                        fl |= 8; // west (x-)
                    }
                    if (y < nXp[t]) {
                        fl |= 16; // east (x+)
                    }
                }
            }
            if (t == 0) {
                f0 = fl;
            } else {
                f1 = fl;
            }
        }
        banderas[baseBan + (relY << 8) + (rz << 4) + rx0] = (uchar) f0;
        banderas[baseBan + (relY << 8) + (rz << 4) + rx0 + 1] = (uchar) f1;
        if (f0 != 0 || f1 != 0) {
            hubo = 1;
        }
    }
    if (hubo != 0) {
        // Idempotente: todos los work-items de la seccion escriben el MISMO valor, asi que el
        // resultado no depende del orden (determinista sin atomicos). (o_-)
        hay[c * nSecMax + s] = (uchar) 1;
    }
}