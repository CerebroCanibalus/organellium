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
//
// [DELTA] (2026-10-31) EL PEDIDO POR JUGADOR (el servidor dedicado). El `static` de arriba es por
// JVM: en single-player el servidor integrado y el cliente son la MISMA JVM, asi que el conjunto
// del cliente lo ve el servidor y el nivel 0 se conserva. En un servidor DEDICADO son dos JVM: el
// conjunto del cliente no existe en el servidor, y el pedido llega por la RED (`CeldasPedidas`).
// Como el servidor tiene VARIOS jugadores, cada uno con su LOD y su corona, el pedido se guarda
// POR JUGADOR y `pedida` pregunta en las dos tablas. `Deposito` no cambia ni una linea. (o_O)
package team.visceral.organellium.worldgen.almacen;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Las celdas (64x64 bloques, solo X/Z) que el LOD quiere a nivel 0. Ver la cabecera del fichero.
 */
public final class PedidoLod {

    /** Ancho de una celda del kombinat, en bloques: `startX() >> 6` es su indice. (o_-) */
    public static final int BLOQUES_POR_CELDA = 64;

    /** Clave de celda: X en los 32 altos, Z en los 32 bajos. (o_-) */
    private static volatile Set<Long> celdas = Set.of();

    /**
     * [DELTA] (2026-10-31) EL PEDIDO POR JUGADOR (servidor dedicado).
     *
     * <p>Un `ConcurrentHashMap` con conjuntos inmutables: el hilo de red publica el pedido y el
     * hilo del deposito lo lee. Sin locks largos: `pedida` solo lee. (o_-)</p>
     */
    private static final Map<UUID, Set<Long>> POR_JUGADOR = new ConcurrentHashMap<>();

    private PedidoLod() {
    }

    /**
     * [DELTA] (2026-10-31) EL CONJUNTO ACTUAL (el del cliente). Lo lee el sincronizador para
     * mandarlo por la red. (o_-)
     */
    public static Set<Long> celdas() {
        return celdas;
    }

    /**
     * [DELTA] (2026-10-31) PUBLICA EL PEDIDO DE UN JUGADOR (servidor dedicado).
     *
     * <p>Lo llama el manejador del payload `CeldasPedidasPayload`. Un conjunto vacio (o null)
     * borra el pedido del jugador: es lo que pasa cuando el cliente deja de querer esa celda. (o_-)</p>
     */
    public static void publicarPorJugador(UUID jugador, Set<Long> nuevas) {
        if (jugador == null) {
            return;
        }
        if (nuevas == null || nuevas.isEmpty()) {
            POR_JUGADOR.remove(jugador);
            return;
        }
        POR_JUGADOR.put(jugador, Set.copyOf(nuevas));
    }

    /** [DELTA] (2026-10-31) EL JUGADOR SE VA: su pedido se borra. (o_-) */
    public static void limpiarPorJugador(UUID jugador) {
        if (jugador != null) {
            POR_JUGADOR.remove(jugador);
        }
    }

    /** [DELTA] (2026-10-31) ¿ALGUN JUGADOR CONECTADO HA PEDIDO ESTA CELDA? (o_-) */
    public static boolean pedidaPorAlguien(long clave) {
        for (Set<Long> pedido : POR_JUGADOR.values()) {
            if (pedido.contains(clave)) {
                return true;
            }
        }
        return false;
    }

    /** [DELTA] (2026-10-31) Cuantos jugadores tienen pedido (para la sonda). (o_-) */
    public static int jugadores() {
        return POR_JUGADOR.size();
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

    /**
     * @return si la celda (en celdas de 64 bloques) hay que conservarla a nivel 0
     *
     * <p>[DELTA] (2026-10-31) PREGUNTA EN LAS DOS TABLAS: la del cliente (single-player) y la de
     * los jugadores (servidor dedicado). En single-player la segunda esta vacia, asi que el
     * resultado es EXACTAMENTE el de antes. (o_-)</p>
     */
    public static boolean pedida(int cx, int cz) {
        Set<Long> actual = celdas;
        if (!actual.isEmpty() && actual.contains(clave(cx, cz))) {
            return true;
        }
        return pedidaPorAlguien(clave(cx, cz));
    }

    /**
     * [DELTA] (2026-10-31) Cuantas celdas se estan pidiendo. Para la sonda: sin numero, esto es
     * "sin medir".
     *
     * <p>Suman el conjunto del cliente y los de los jugadores (servidor dedicado). En single-player
     * el segundo es SIEMPRE vacio, asi que el numero es EXACTAMENTE el de antes. (o_-)</p>
     */
    public static int cuantas() {
        int n = celdas.size();
        for (Set<Long> pedido : POR_JUGADOR.values()) {
            n += pedido.size();
        }
        return n;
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
