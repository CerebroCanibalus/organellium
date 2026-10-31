// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL PEDIDO DE NIVEL 0.
//
// Lo que se fija: que por DEFECTO no se pida nada (el deposito sigue tirando el nivel 0 como
// siempre), que la clave de celda sea la de 64 bloques y que `publicar` COPIE (el cliente publica
// desde el hilo de render y el deposito lee desde el suyo: si compartieran la misma coleccion
// mutable, una iteracion concurrente seria un `ConcurrentModificationException` en el hilo del
// worldgen, o sea terreno que falta sin error visible).
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PedidoLodTest {

    @AfterEach
    void limpiar() {
        PedidoLod.limpiar();
    }

    /** Por defecto no se pide nada: cero regresion para quien no use el LOD del almacen. (o_-) */
    @Test
    void porDefectoNoSePideNada() {
        PedidoLod.limpiar();

        assertEquals(0, PedidoLod.cuantas());
        assertFalse(PedidoLod.pedida(0, 0));
        assertFalse(PedidoLod.pedida(-3, 7));
    }

    /** Publicar y preguntar: lo pedido se conserva, lo demas no. (o_-) */
    @Test
    void loPedidoSeConservaYLoDemasNo() {
        Set<Long> celdas = new HashSet<>();
        celdas.add(PedidoLod.clave(2, -3));
        PedidoLod.publicar(celdas);

        assertEquals(1, PedidoLod.cuantas());
        assertTrue(PedidoLod.pedida(2, -3));
        assertFalse(PedidoLod.pedida(-3, 2), "la clave no puede ser simetrica");
        assertFalse(PedidoLod.pedida(2, 3));
    }

    /**
     * La clave de BLOQUE usa celdas de 64 y `floorDiv`, no `/`: con `/` una coordenada negativa
     * caeria en la celda 0 y se conservaria el nivel 0 de la celda equivocada. (x_x)
     */
    @Test
    void laClaveDeBloqueRedondeaHaciaAbajo() {
        assertEquals(PedidoLod.clave(0, 0), PedidoLod.claveDeBloque(0, 0));
        assertEquals(PedidoLod.clave(0, 0), PedidoLod.claveDeBloque(63, 63));
        assertEquals(PedidoLod.clave(1, 1), PedidoLod.claveDeBloque(64, 64));

        // El caso que rompe con `/`: -1 / 64 da 0 en Java, floorDiv da -1. (o_O)
        assertEquals(PedidoLod.clave(-1, -1), PedidoLod.claveDeBloque(-1, -1));
        assertEquals(PedidoLod.clave(-1, 0), PedidoLod.claveDeBloque(-64, 0));
    }

    /** Publicar COPIA: cambiar la coleccion de origen despues no cambia lo publicado. (x_x) */
    @Test
    void publicarCopia() {
        Set<Long> celdas = new HashSet<>();
        celdas.add(PedidoLod.clave(5, 5));
        PedidoLod.publicar(celdas);

        celdas.add(PedidoLod.clave(6, 6));
        celdas.clear();

        assertEquals(1, PedidoLod.cuantas(), "lo publicado no cambia con el original");
        assertTrue(PedidoLod.pedida(5, 5));
        assertFalse(PedidoLod.pedida(6, 6));
    }

    /** Publicar vacio o null es lo mismo que limpiar: nadie tiene que recordar cual usar. (o_-) */
    @Test
    void publicarVacioEquivaleALimpiar() {
        PedidoLod.publicar(Set.of(PedidoLod.clave(1, 1)));
        PedidoLod.publicar(Set.of());
        assertFalse(PedidoLod.pedida(1, 1));

        PedidoLod.publicar(Set.of(PedidoLod.clave(1, 1)));
        PedidoLod.publicar(null);
        assertFalse(PedidoLod.pedida(1, 1));
    }
}
