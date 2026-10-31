// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DE `quitar`: sacar una seccion del mapa SIN pasar por el desalojo.
//
// POR QUE EXISTE: el mip construye el nivel 1 y suelta el nivel 0 (que es un buffer de paso, no el
// almacen: a nivel 0 una celda son 12,58 MB y el presupuesto solo da 21). `quitar` es esa puerta.
//
// LA REGLA QUE NO SE ROMPE: una seccion con `refs > 0` (el mesher leyendola) NO se tira, ni por
// desalojo ni por aqui. Tirarla es leer basura. (o_O)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;

class AlmacenQuitarTest {

    private static Almacen de(int secciones) {
        return new Almacen((long) secciones * LodSeccion.BYTES_VACIA);
    }

    /** Quitar saca la seccion del mapa y no cuenta como desalojo. (o_-) */
    @Test
    void quitarSacaLaSeccion() {
        Almacen a = de(4);
        a.seccion(0, 1, 2, 3);

        assertTrue(a.quitar(0, 1, 2, 3), "estaba y se saco");

        assertNull(a.siExiste(0, 1, 2, 3), "ya no esta");
        assertEquals(0, a.secciones());
        assertEquals(0, a.desalojos(), "no es un desalojo: es una salida ordenada");
    }

    /** Quitar dos veces: la segunda dice que no. (o_-) */
    @Test
    void quitarDosVecesEsFalseLaSegunda() {
        Almacen a = de(4);
        a.seccion(0, 0, 0, 0);

        assertTrue(a.quitar(0, 0, 0, 0));
        assertFalse(a.quitar(0, 0, 0, 0));
    }

    /** Una seccion VIVA no se tira: la regla de siempre, tambien aqui. (x_x) */
    @Test
    void quitarNoTiraUnaSeccionViva() {
        Almacen a = de(4);
        LodSeccion viva = a.seccion(0, 0, 0, 0);
        viva.retener();

        assertFalse(a.quitar(0, 0, 0, 0), "tiene refs>0: no se toca");

        assertNotNull(a.siExiste(0, 0, 0, 0), "sigue ahi");
        assertEquals(1, a.secciones());
    }
}
