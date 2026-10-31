// [DELTA] (2026-10-30) - Module: neoforge
//
// EL PEDIDO DE NIVEL 0: que celdas quiere el LOD a 1 bloque por voxel.
//
// EL PROBLEMA QUE RESUELVE: el deposito TIRA el nivel 0 en cuanto sus ocho hijos producen el padre
// de nivel 1 (`Deposito.mips`), y hace bien: a nivel 0 una celda son 12,58 MB (48 secciones de
// 256 KB), asi que 256 MB dan 21 celdas. Pero el LOD dibuja justo de ahi, y con el nivel 0 tirado
// no encuentra NADA (medido 30-10: `[lod]` ni siquiera aparecia porque `piezas.isEmpty()` retornaba
// antes de publicar la sonda).
//
// POR QUE NO UN RADIO ALREDEDOR DEL JUGADOR: porque 12,58 MB por celda lo hace inviable (un radio
// de 1 celda son 9 celdas = 113 MB, casi la mitad del presupuesto, para dibujar terreno que los
// chunks ya cubren). Lo que el LOD necesita es una CORONA: desde donde acaban los chunks hasta su
// radio. El cliente es el unico que sabe cual es esa corona (`FuenteAlmacen`: anillo + `fueraDeLos
// Chunks`), asi que es el que PIDE.
//
// CONTRATO: el cliente publica el conjunto de celdas (en celdas de 64 bloques, solo X/Z) y el
// deposito, al ir a tirar el nivel 0 de una seccion, mira si su celda esta pedida. Si lo esta, la
// deja. Si el cliente no publica nada (LOD apagado, paseador apagado, jugador en el menu), el
// comportamiento es EXACTAMENTE el de antes: se tira todo. Cero regresion por defecto. (⌒‿⌒)
//
// ES CROSS-THREAD Y A PROPOSITO SIN LOCKS: el cliente publica un conjunto INMUTABLE nuevo y lo
// cambia por referencia (`volatile`). El hilo del deposito lee la referencia una vez por seccion.
// Nada de sincronizar el mundo del render con el del worldgen: eso es un interbloqueo esperando.
// (x_x)
package team.visceral.organellium.worldgen.almacen;

import java.util.Set;

/**
 * Las celdas (64x64 bloques, solo X/Z) que el LOD quiere a nivel 0. Ver la cabecera del fichero.
 */
public final class PedidoLod {

    /** Ancho de una celda del kombinat, en bloques: `startX() >> 6` es su indice. (o_-) */
    public static final int BLOQUES_POR_CELDA = 64;

    /** Clave de celda: X en los 32 altos, Z en los 32 bajos. (o_-) */
    private static volatile Set<Long> celdas = Set.of();

    private PedidoLod() {
    }

    /**
     * Publica el conjunto de celdas pedidas. Se llama desde el hilo de render; el deposito lee.
     *
     * @param nuevas celdas (clave {@link #clave}) que hay que conservar a nivel 0
     */
    public static void publicar(Set<Long> nuevas) {
        celdas = (nuevas == null || nuevas.isEmpty()) ? Set.of() : Set.copyOf(nuevas);
    }

    /** Deja de pedir nada: el deposito vuelve a tirar todo el nivel 0. (o_-) */
    public static void limpiar() {
        celdas = Set.of();
    }

    /** @return si la celda (en celdas de 64 bloques) hay que conservarla a nivel 0 */
    public static boolean pedida(int cx, int cz) {
        Set<Long> actual = celdas;
        return !actual.isEmpty() && actual.contains(clave(cx, cz));
    }

    /** Cuantas celdas se estan pidiendo. Para la sonda: sin numero, esto es "sin medir". (o_-) */
    public static int cuantas() {
        return celdas.size();
    }

    /** Clave de celda a partir de su indice de celda. (o_-) */
    public static long clave(int cx, int cz) {
        return ((long) cx << 32) | (cz & 0xFFFFFFFFL);
    }

    /** Clave de celda a partir de una coordenada de BLOQUE. (o_-) */
    public static long claveDeBloque(int bx, int bz) {
        return clave(Math.floorDiv(bx, BLOQUES_POR_CELDA), Math.floorDiv(bz, BLOQUES_POR_CELDA));
    }
}
