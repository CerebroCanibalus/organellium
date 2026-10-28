// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E2 - PRODUCTOR CPU DE LA MISMA CELDA. Dos usos, los dos necesarios:
//   1. ORACULO de paridad: el gate compara GPU vs esto, y esto contra vanilla.
//   2. RESPALDO: si el device no esta o el despacho se cuelga, el consumidor recibe un
//      producto identico en forma y el resto del sistema no se entera (L10: el motor se
//      elige por CAPACIDAD, no por latencia).
//
// El codigo es el mismo bucle que el kernel, escrito una vez en Java. (o_-)
package team.visceral.organellium.worldgen.estructuras;

import java.util.Arrays;

public final class EstructurasStartCpu {

    private EstructurasStartCpu() {
    }

    /** Registros crudos (4 ints cada uno) en el mismo formato que el kernel. */
    public static int[] crudos(EstructurasRegistro registro, int celdaChunkX, int celdaChunkZ,
                               int lado, int halo, int[] nSalida) {
        int ladoReticula = lado + 2 * halo;
        int origenX = celdaChunkX - halo;
        int origenZ = celdaChunkZ - halo;
        int nSets = registro.nSoportados();
        int max = ladoReticula * ladoReticula * Math.max(1, nSets);
        int[] datos = new int[max * EstructurasProducto.PASO];
        int n = 0;

        long semilla = registro.semilla();
        int[] params = registro.params();
        for (int lz = 0; lz < ladoReticula; lz++) {
            for (int lx = 0; lx < ladoReticula; lx++) {
                int id = lx + ladoReticula * lz;
                int cx = origenX + lx;
                int cz = origenZ + lz;
                for (int s = 0; s < nSets; s++) {
                    int base = s * EstructurasRegistro.PASO;
                    int tipo = params[base + EstructurasRegistro.P_TIPO];
                    if (tipo != EstructurasRegistro.TIPO_RANDOM_SPREAD_LINEAL
                            && tipo != EstructurasRegistro.TIPO_RANDOM_SPREAD_TRIANGULAR) {
                        continue;
                    }
                    int spacing = params[base + EstructurasRegistro.P_SPACING];
                    int separation = params[base + EstructurasRegistro.P_SEPARATION];
                    boolean lineal = tipo == EstructurasRegistro.TIPO_RANDOM_SPREAD_LINEAL;
                    int salt = params[base + EstructurasRegistro.P_SALT];

                    long potencial = EstructurasLcg.potencialStructureChunk(semilla, cx, cz,
                            spacing, separation, lineal, salt);
                    int px = (int) (potencial >> 32);
                    int pz = (int) potencial;
                    if (px != cx || pz != cz) {
                        continue;
                    }

                    float frecuencia = Float.intBitsToFloat(params[base + EstructurasRegistro.P_FREQ_BITS]);
                    if (frecuencia < 1.0F
                            && !EstructurasLcg.probabilityReducer(semilla, cx, cz, salt, frecuencia)) {
                        continue;
                    }

                    int o = n * EstructurasProducto.PASO;
                    datos[o] = id;
                    datos[o + 1] = params[base + EstructurasRegistro.P_ESTRUCTURA];
                    datos[o + 2] = EstructurasProducto.SENTINELA_Y;
                    datos[o + 3] = params[base + EstructurasRegistro.P_ORIGEN];
                    n++;
                }
            }
        }
        nSalida[0] = n;
        return datos;
    }

    public static EstructurasProducto producir(EstructurasRegistro registro, int celdaChunkX,
                                               int celdaChunkZ, int lado, int halo) {
        int[] n = new int[1];
        int[] crudos = crudos(registro, celdaChunkX, celdaChunkZ, lado, halo, n);
        return EstructurasProducto.desdeRegistros(celdaChunkX, celdaChunkZ, lado, halo,
                Arrays.copyOf(crudos, Math.max(1, n[0] * EstructurasProducto.PASO)), n[0]);
    }
}