// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E2 - `EstructurasProducto`: el producto de STRUCTURE_STARTS como DATO, no como future.
//
// Una celda de `lado` x `lado` chunks (16x16 = 256) se produce con un HALO de 8 chunks
// por lado (el radio que exige `createReferences`), asi que la reticula es
// (lado + 2*halo)^2 = 32x32 = 1024 work-items por despacho. El interior de la celda
// queda CUBIERTO: sus 289 vecinos ya estan en el buffer.
//
// Registro: 4 ints por start candidato -> (chunkLocalIdx, structureId, y, saltIdx)
//   chunkLocalIdx = lx + ladoReticula*lz   (lx,lz relativos a la esquina CON halo)
//   y             = SENTINELA_Y mientras la altura no sea producto de la celda
//   saltIdx       = indice del conjunto en el buffer del kernel
//
// Se puede leer desde CPU sin copia mientras la onda no lo pise (L25: lectura
// BLOQUEANTE cuando el dato ya esta). (^o^)
package team.visceral.organellium.worldgen.estructuras;

import java.util.Arrays;

public final class EstructurasProducto {

    /** Aun no hay altura: la altura es producto de la celda (NOISE) y llega por otra via. */
    public static final int SENTINELA_Y = Integer.MIN_VALUE;

    /** Ints por registro. */
    public static final int PASO = 4;

    private final int celdaChunkX;
    private final int celdaChunkZ;
    private final int lado;
    private final int halo;
    private final int ladoReticula;

    private final int[] datos;
    private final int n;
    /** `inicio[i]` = primer registro del chunk local i; `inicio[i+1]-inicio[i]` = cuantos. */
    private final int[] inicio;
    private final int yPendientes;

    private EstructurasProducto(int celdaChunkX, int celdaChunkZ, int lado, int halo,
                                int[] datos, int n, int[] inicio, int yPendientes) {
        this.celdaChunkX = celdaChunkX;
        this.celdaChunkZ = celdaChunkZ;
        this.lado = lado;
        this.halo = halo;
        this.ladoReticula = lado + 2 * halo;
        this.datos = datos;
        this.n = n;
        this.inicio = inicio;
        this.yPendientes = yPendientes;
    }

    public int celdaChunkX() {
        return this.celdaChunkX;
    }

    public int celdaChunkZ() {
        return this.celdaChunkZ;
    }

    public int ladoReticula() {
        return this.ladoReticula;
    }

    public int n() {
        return this.n;
    }

    public int yPendientes() {
        return this.yPendientes;
    }

    public int[] datos() {
        return this.datos;
    }

    public int[] inicio() {
        return this.inicio;
    }

    /** Llave de cache: la celda interior. */
    public static long llave(int celdaChunkX, int celdaChunkZ) {
        return ((long) celdaChunkX << 32) ^ (celdaChunkZ & 0xFFFFFFFFL);
    }

    public long llave() {
        return llave(this.celdaChunkX, this.celdaChunkZ);
    }

    /** El chunk cae en el interior (con halo completo) de esta celda. (o_-) */
    public boolean cubre(int chunkX, int chunkZ) {
        return chunkX >= this.celdaChunkX && chunkX < this.celdaChunkX + this.lado
                && chunkZ >= this.celdaChunkZ && chunkZ < this.celdaChunkZ + this.lado;
    }

    public int indiceLocal(int chunkX, int chunkZ) {
        int lx = chunkX - this.celdaChunkX + this.halo;
        int lz = chunkZ - this.celdaChunkZ + this.halo;
        return lx + this.ladoReticula * lz;
    }

    /** Cuantos starts candidatos hay en ese chunk. */
    public int cuantos(int chunkX, int chunkZ) {
        int i = indiceLocal(chunkX, chunkZ);
        if (i < 0 || i + 1 >= this.inicio.length) {
            return 0;
        }
        return this.inicio[i + 1] - this.inicio[i];
    }

    public int estructura(int chunkX, int chunkZ, int k) {
        int i = indiceLocal(chunkX, chunkZ);
        int registro = this.inicio[i] + k;
        return this.datos[registro * PASO + 1];
    }

    public int y(int chunkX, int chunkZ, int k) {
        int i = indiceLocal(chunkX, chunkZ);
        int registro = this.inicio[i] + k;
        return this.datos[registro * PASO + 2];
    }

    public int saltIdx(int chunkX, int chunkZ, int k) {
        int i = indiceLocal(chunkX, chunkZ);
        int registro = this.inicio[i] + k;
        return this.datos[registro * PASO + 3];
    }

    /**
     * Construye el producto a partir de los registros crudos del kernel (que pueden
     * venir en cualquier orden porque el contador es atomico) y los agrupa por chunk
     * local. El orden DENTRO de un chunk es el de llegada: no importa, cada registro es
     * un start independiente. (mu_mu)
     */
    public static EstructurasProducto desdeRegistros(int celdaChunkX, int celdaChunkZ, int lado,
                                                     int halo, int[] crudos, int n) {
        int celdas = (lado + 2 * halo) * (lado + 2 * halo);
        int[] cuenta = new int[celdas];
        int yPendientes = 0;
        int validos = 0;
        for (int k = 0; k < n; k++) {
            int idx = crudos[k * PASO];
            if (idx < 0 || idx >= celdas) {
                continue;
            }
            cuenta[idx]++;
            if (crudos[k * PASO + 2] == SENTINELA_Y) {
                yPendientes++;
            }
            validos++;
        }
        int[] inicio = new int[celdas + 1];
        int suma = 0;
        for (int i = 0; i < celdas; i++) {
            inicio[i] = suma;
            suma += cuenta[i];
        }
        inicio[celdas] = suma;

        int[] datos = new int[validos * PASO];
        int[] cursor = Arrays.copyOf(inicio, celdas);
        for (int k = 0; k < n; k++) {
            int idx = crudos[k * PASO];
            if (idx < 0 || idx >= celdas) {
                continue;
            }
            int destino = cursor[idx]++;
            System.arraycopy(crudos, k * PASO, datos, destino * PASO, PASO);
        }
        return new EstructurasProducto(celdaChunkX, celdaChunkZ, lado, halo, datos, validos,
                inicio, yPendientes);
    }

    @Override
    public String toString() {
        return "EstructurasProducto[celda=" + this.celdaChunkX + "," + this.celdaChunkZ
                + " lado=" + this.lado + " halo=" + this.halo + " n=" + this.n
                + " yPendientes=" + this.yPendientes + "]";
    }
}