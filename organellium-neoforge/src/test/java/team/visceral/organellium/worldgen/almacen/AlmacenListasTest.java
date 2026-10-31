// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DE `retenerListas`: la puerta del renderer al almacen.
//
// Dos reglas y las dos son de correccion, no de comodidad:
//  1. SOLO SECCIONES TERMINADAS. El almacen registra la seccion ANTES de escribirla (el voxelizador
//     la rellena despues), asi que devolver una a medias es dibujar terreno que no existe. El
//     sintoma seria un parpadeo de agujeros cada vez que entra una celda. (o_O)
//  2. LAS RETIENE. El desalojo no tira una seccion con `refs > 0`, pero sin retener, entre la
//     busqueda y el meshing la seccion puede desaparecer y el mesher lee un array que ya no esta.
//     El que llama TIENE que soltarlas: no soltarlas las clava para siempre. (x_x)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;

class AlmacenListasTest {

    private static Almacen de(int secciones) {
        return new Almacen((long) secciones * LodSeccion.BYTES_VACIA);
    }

    /** Una seccion a medio escribir NO sale: es terreno que aun no existe. (o_O) */
    @Test
    void unaSeccionSinMarcarNoSale() {
        Almacen a = de(8);
        a.seccion(1, 0, 0, 0);

        assertTrue(a.retenerListas(1, 0, 0, 0, 0, 0, 0).isEmpty(), "sin marcar, no se entrega");
    }

    /** Marcada, sale. Y viene RETENIDA: refs=1. (o_-) */
    @Test
    void laSeccionMarcadaSaleRetenida() {
        Almacen a = de(8);
        LodSeccion s = a.seccion(1, 0, 0, 0);
        s.marcarListo();

        List<LodSeccion> fuera = a.retenerListas(1, 0, 0, 0, 0, 0, 0);

        assertEquals(1, fuera.size());
        assertEquals(1, fuera.get(0).refs(), "viene retenida");
        assertEquals(s.clave(), fuera.get(0).clave());

        assertTrue(fuera.get(0).soltar(), "soltarla la deja libre");
        assertEquals(0, s.refs());
    }

    /** La caja manda: fuera de ella no se entrega nada. (o_-) */
    @Test
    void laCajaRecorta() {
        Almacen a = de(16);
        a.seccion(1, 0, 0, 0).marcarListo();
        a.seccion(1, 5, 0, 0).marcarListo();

        List<LodSeccion> fuera = a.retenerListas(1, -1, -1, -1, 1, 1, 1);

        assertEquals(1, fuera.size(), "solo la de dentro de la caja");
        assertEquals(0, fuera.get(0).sx());

        for (LodSeccion s : fuera) {
            s.soltar();
        }
    }

    /** El nivel tambien manda: pedir nivel 1 no devuelve nivel 0. (x_x) */
    @Test
    void elNivelSepara() {
        Almacen a = de(16);
        a.seccion(0, 0, 0, 0).marcarListo();

        assertTrue(a.retenerListas(1, 0, 0, 0, 0, 0, 0).isEmpty(), "nivel 1 no tiene la de nivel 0");
        assertEquals(1, a.retenerListas(0, 0, 0, 0, 0, 0, 0).size());
    }
}
