// [DELTA] S1 del plan `atlas-disperso.md` (2026-12-15): EL CONTRATO DE PAGINAS.
//
// QUE ES: la contabilidad LOGICA del atlas disperso, a DOS ESCALAS. El tile de un slot es
// 256x16 y la pagina fisica del device es 128x128 (medido: bloque=128x128x1), asi que:
//   - un tile ocupa DOS columnas de pagina (256/128) y UNA OCTAVA parte de una fila de pagina;
//   - una pagina la comparten 8 slots CONSECUTIVOS (layout agrupado: 8 filas de 16 texeles).
// La residencia es por PAGINA, no por tile: una pagina se puede volver a la pagina CERO solo
// cuando NINGUNO de sus 8 slots la reclama. Un tile que pide escritura arrastra a sus 7 vecinos
// (peor caso x8 el residente, mucho menos que el atlas entero).
//
// PURO: no toca Vulkan. Lo usan los JUnit y el render (que traduce los cambios a binds).
package team.visceral.organellium.render.lighting;

/**
 * Contabilidad de paginas del atlas disperso: reclamos por slot y refcount por pagina.
 *
 * <p>{@link #reclamar} y {@link #soltar} devuelven las paginas cuyo estado FISICO cambia (pasar a
 * privada o volver a cero), que es lo unico que el render tiene que atar. (o_-)</p>
 */
public final class ContratoPaginas {

    private final int tilesPorFila;
    private final int paginasPorTileX;
    private final int tilesPorPaginaY;
    private final int paginasX;

    /** Cuantos slots reclaman cada pagina. {@code > 0} => la pagina es PRIVADA. */
    private final int[] reclamantes;
    /** Si el slot ya esta reclamando (idempotencia de `reclamar`). */
    private final boolean[] reclamados;
    /** Salida de las ultimas paginas cuyo estado cambio (2 como mucho). */
    private final int[] cambiadas = new int[2];

    public ContratoPaginas(int slots, int tilesPorFila, int tileW, int tileH, int paginaW, int paginaH) {
        if (tileW % paginaW != 0 || paginaH % tileH != 0) {
            throw new IllegalArgumentException("tile " + tileW + "x" + tileH + " y pagina "
                    + paginaW + "x" + paginaH + ": el contrato exige pagina que divide al tile a lo"
                    + " ancho y tile que divide a la pagina a lo alto");
        }
        this.tilesPorFila = tilesPorFila;
        this.paginasPorTileX = tileW / paginaW;
        this.tilesPorPaginaY = paginaH / tileH;
        this.paginasX = (tilesPorFila * tileW + paginaW - 1) / paginaW;
        // [DELTA] S1-bis (2026-12-15): la altura va en FILAS DE PAGINA enteras (el layout agrupado
        // mete ORG_TILES_POR_PAGINA filas de tile en cada una): 500 filas de tile => 63 de pagina.
        int filasDeTile = (slots + tilesPorFila - 1) / tilesPorFila;
        int filas = (filasDeTile + tilesPorPaginaY - 1) / tilesPorPaginaY;
        this.reclamantes = new int[paginasX * filas];
        this.reclamados = new boolean[slots];
    }

    /** La columna de pagina (px) de la i-esima pagina del slot. */
    public int paginaX(int slot, int i) {
        // [DELTA] S1-bis: el layout AGRUPADO (organellium_layout.glsl): la fila de pagina del slot
        // es `slot / 8` y dentro de ella la columna de tile es el resto modulo tilesPorFila.
        return (slot / tilesPorPaginaY) % tilesPorFila * paginasPorTileX + i;
    }

    /** La fila de pagina (py) del slot. */
    public int paginaY(int slot) {
        return (slot / tilesPorPaginaY) / tilesPorFila;
    }

    /** El id plano de la i-esima pagina del slot. */
    public int paginaId(int slot, int i) {
        return paginaY(slot) * paginasX + paginaX(slot, i);
    }

    /**
     * El slot pasa a PRIVADA. Devuelve cuantas paginas cambiaron de estado (0 si ya estaba, o si
     * sus paginas ya eran privadas por otros slots) y las deja en {@link #cambiadas}.
     */
    public int reclamar(int slot) {
        if (reclamados[slot]) {
            return 0;
        }
        reclamados[slot] = true;
        int n = 0;
        for (int i = 0; i < paginasPorTileX; i++) {
            int id = paginaId(slot, i);
            if (reclamantes[id]++ == 0) {
                cambiadas[n++] = id;
            }
        }
        return n;
    }

    /**
     * El slot suelta su reclamo. Devuelve cuantas paginas vuelven a CERO y las deja en
     * {@link #cambiadas}.
     */
    public int soltar(int slot) {
        if (!reclamados[slot]) {
            return 0;
        }
        reclamados[slot] = false;
        int n = 0;
        for (int i = 0; i < paginasPorTileX; i++) {
            int id = paginaId(slot, i);
            if (--reclamantes[id] == 0) {
                cambiadas[n++] = id;
            }
        }
        return n;
    }

    /** La pagina que cambio en la ultima llamada (i &lt; el numero devuelto). */
    public int cambiada(int i) {
        return cambiadas[i];
    }

    /** La columna de una pagina por id plano. */
    public int columna(int id) {
        return id % paginasX;
    }

    /** La fila de una pagina por id plano. */
    public int fila(int id) {
        return id / paginasX;
    }

    /** Si la pagina es PRIVADA hoy (algun slot la reclama). */
    public boolean esPrivada(int id) {
        return reclamantes[id] > 0;
    }

    /** Cuantas paginas tiene el atlas (telemetria / recorridos). */
    public int total() {
        return reclamantes.length;
    }

    /** Cuantas paginas son hoy PRIVADAS (telemetria). */
    public int privadas() {
        int n = 0;
        for (int r : reclamantes) {
            if (r > 0) {
                n++;
            }
        }
        return n;
    }

    /** Cuantos slots reclaman hoy (telemetria). */
    public int slotsReclamados() {
        int n = 0;
        for (boolean b : reclamados) {
            if (b) {
                n++;
            }
        }
        return n;
    }
}
