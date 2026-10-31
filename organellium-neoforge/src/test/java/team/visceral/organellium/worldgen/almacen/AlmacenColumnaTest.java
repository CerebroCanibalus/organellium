// [DELTA] (2026-10-31, D1) - Module: neoforge
//
// LA PUERTA DE `hayColumna`. Es la pregunta que hace el LOD para decidir si puede dibujar a un
// nivel o tiene que subir al padre, asi que su respuesta tiene que ser la MISMA que la de
// `retenerListas` menos la retencion: si dijera que si donde el mesher no encuentra nada, el
// respaldo no se dispara y queda un agujero; si dijera que no donde si hay, se dibuja mas grueso
// de lo necesario y se pierde detalle sin motivo. (o_-)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;

class AlmacenColumnaTest {

    private static final long PRESUPUESTO = 100L * LodSeccion.BYTES_VACIA;

    /** Almacen vacio: no hay columna en ningun nivel. (o_-) */
    @Test
    void almacenVacioNoTieneColumna() {
        Almacen a = new Almacen(PRESUPUESTO);

        for (int nivel = 0; nivel <= 2; nivel++) {
            assertFalse(a.hayColumna(nivel, 0, 0, 0, 3), "vacio, nivel " + nivel);
        }
    }

    /** Una seccion a medio escribir NO cuenta: el mesher no la puede leer. (x_x) */
    @Test
    void unaSeccionSinTerminarNoCuenta() {
        Almacen a = new Almacen(PRESUPUESTO);
        a.seccion(0, 0, 0, 0);

        assertFalse(a.hayColumna(0, 0, 0, 0, 3), "sin marcarListo no esta lista");
    }

    /** Marcada lista, la columna existe. (^o^) */
    @Test
    void unaSeccionTerminadaSiCuenta() {
        Almacen a = new Almacen(PRESUPUESTO);
        a.seccion(0, 0, 1, 0).marcarListo();

        assertTrue(a.hayColumna(0, 0, 0, 0, 3), "la seccion sy=1 esta dentro de la franja");
    }

    /** Fuera de la franja de altura no hay nada, aunque la columna tenga secciones. (o_-) */
    @Test
    void fueraDeLaFranjaNoCuenta() {
        Almacen a = new Almacen(PRESUPUESTO);
        a.seccion(0, 0, 7, 0).marcarListo();

        assertFalse(a.hayColumna(0, 0, 0, 0, 3), "sy=7 esta fuera de 0..3");
        assertTrue(a.hayColumna(0, 0, 0, 7, 7), "pero dentro de 7..7");
    }

    /** Otro nivel es otra rejilla: una seccion de nivel 1 no responde por el nivel 0. (o_-) */
    @Test
    void cadaNivelTieneSuRejilla() {
        Almacen a = new Almacen(PRESUPUESTO);
        a.seccion(1, 0, 0, 0).marcarListo();

        assertTrue(a.hayColumna(1, 0, 0, 0, 3), "nivel 1 presente");
        assertFalse(a.hayColumna(0, 0, 0, 0, 3), "nivel 0 ausente");
    }

    /** Consultar NO retiene: la seccion sigue siendo desalojable despues de preguntar. (o_O) */
    @Test
    void consultarNoRetiene() {
        Almacen a = new Almacen(PRESUPUESTO);
        LodSeccion s = a.seccion(0, 0, 0, 0);
        s.marcarListo();

        a.hayColumna(0, 0, 0, 0, 3);

        assertTrue(a.quitar(0, 0, 0, 0), "refs sigue a 0, asi que se puede sacar");
        assertFalse(a.hayColumna(0, 0, 0, 0, 3), "y ya no esta");
    }
}
