// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL DESALOJO POR GRUPO.
//
// MEDIDO 30-10: en la corrida de cero el almacen escribio 48 celdas y desalojo 13 SECCIONES. Una
// celda son 48 secciones, asi que 13 sueltas son trozos de celda: el mapa queda con 12 secciones de
// una celda y 36 de otra, y el LOD dibuja un agujero de 32 bloques en medio de terreno que si tiene.
// El sintoma es "el LOD tiene parches", que se confunde con un fallo del mesher. (o_O)
//
// LA REGLA: el desalojo va por GRUPO (la celda). Un grupo se va ENTERO o no se va. Y sigue en pie la
// regla de siempre: una seccion con `refs > 0` no se toca, asi que un grupo con UNA seccion viva
// tampoco se puede desalojar (se salta y se busca otro).
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;

class AlmacenGruposTest {

    private static Almacen de(int secciones) {
        return new Almacen((long) secciones * LodSeccion.BYTES_VACIA);
    }

    /** Al pasarse del presupuesto se va el grupo mas viejo ENTERO, no una seccion suelta. (o_O) */
    @Test
    void elDesalojoNoParteUnGrupo() {
        Almacen a = de(3);
        a.seccion(0, 0, 0, 0, 100L);
        a.seccion(0, 1, 0, 0, 100L);
        a.seccion(0, 2, 0, 0, 200L);
        assertEquals(3, a.secciones(), "tres secciones caben en tres");

        a.seccion(0, 3, 0, 0, 300L);   // la cuarta fuerza el desalojo

        assertEquals(2, a.secciones(), "se fue el grupo 100 ENTERO (dos secciones)");
        assertEquals(2, a.desalojos(), "el contador cuenta secciones, no grupos");
        assertNull(a.siExiste(0, 0, 0, 0), "la primera del grupo 100");
        assertNull(a.siExiste(0, 1, 0, 0), "y su hermana: el grupo no se parte");
        assertNotNull(a.siExiste(0, 2, 0, 0), "el grupo 200 sigue");
        assertNotNull(a.siExiste(0, 3, 0, 0), "el nuevo sigue");
    }

    /**
     * Un grupo con UNA seccion viva no se puede desalojar: se salta entero y se busca otro. Si se
     * partiera, la seccion viva se quedaria sin sus vecinas y el mesher leeria medio agujero. (x_x)
     */
    @Test
    void unGrupoConUnaSeccionVivaNoSeToca() {
        Almacen a = de(3);
        LodSeccion viva = a.seccion(0, 0, 0, 0, 100L);
        a.seccion(0, 1, 0, 0, 100L);
        viva.retener();                       // el mesher la esta leyendo
        a.seccion(0, 2, 0, 0, 200L);

        a.seccion(0, 3, 0, 0, 300L);          // fuerza desalojo: el 100 no se puede, cae el 200

        assertNotNull(a.siExiste(0, 0, 0, 0), "la viva sigue");
        assertNotNull(a.siExiste(0, 1, 0, 0), "y su hermana tambien: el grupo no se parte");
        assertNull(a.siExiste(0, 2, 0, 0), "se fue el grupo 200");
        assertEquals(3, a.secciones());
    }

    /** Sin grupo, cada seccion es su propio grupo: el comportamiento de antes no cambia. (o_-) */
    @Test
    void sinGrupoCadaSeccionVaSola() {
        Almacen a = de(2);
        a.seccion(0, 0, 0, 0);
        a.seccion(0, 1, 0, 0);
        a.seccion(0, 2, 0, 0);

        assertEquals(2, a.secciones());
        assertNull(a.siExiste(0, 0, 0, 0), "la mas vieja se fue sola");
        assertNotNull(a.siExiste(0, 1, 0, 0));
        assertNotNull(a.siExiste(0, 2, 0, 0));
    }
}
