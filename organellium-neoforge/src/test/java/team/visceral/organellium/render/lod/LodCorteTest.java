// [DELTA] (2026-10-31, D1) - Module: neoforge
//
// LA PUERTA DEL CORTE. `FuenteAlmacen.cortar` decide que columnas se dibujan cuando el respaldo
// jerarquico hace que vecinas acaben en niveles distintos. Su contrato son DOS invariantes, y las
// dos se pueden romper sin un solo error en el log:
//
//   1. NINGUN nodo dibujado tiene un ancestro dibujado  -> si no, la malla del padre cubre al hijo
//      y la misma cara se dibuja dos veces (z-fighting, y el doble de vertices para el mismo pixel).
//   2. NINGUN nodo dibujado tiene un descendiente dibujado -> lo mismo, al reves.
//
// La regla que las cumple es "el mas grueso gana": si el padre entra en el plan, el area se dibuja
// ENTERA a su nivel. Se pierde detalle en una franja de un nodo de ancho y se gana que no haya ni
// hueco ni doble geometria. (o_O)
package team.visceral.organellium.render.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.lod.LodSeccion;

class LodCorteTest {

    private static final int NIVEL_MAX = 2;

    /** Sin padres en el plan no se toca nada: cuatro hermanos de nivel 0 sobreviven los cuatro. (o_-) */
    @Test
    void sinPadresNoSeTocaNada() {
        Set<Long> in = new LinkedHashSet<>();

        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                in.add(LodSeccion.clave(0, dx, 0, dz));
            }
        }

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(4, out.size(), "cuatro columnas de nivel 0 sin padre en el plan");
    }

    /**
     * [DELTA] (2026-10-31) EL FINO GANA SI EL PADRE ESTA ENTERO CUBIERTO.
     *
     * <p>La regla cambio (lo decidio la medicion): antes ganaba el GRUESO siempre y eso se comia
     * el nivel 0 de la costura (MEDIDO 31-10: `n0Ok=65` columnas con datos a nivel 0 y solo 8
     * dibujadas a nivel 0, porque su padre de nivel 1 las tapaba). Ahora gana el fino CUANDO CUBRE
     * ENTERO el area del padre; si no lo cubre entero, el padre se queda (test de al lado).</p>
     *
     * <p>LA REFERENCIA: Distant Horizons, el nivel es una propiedad del NODO y el nodo mas fino es
     * el que se dibuja cuando hay datos para el.</p>
     */
    @Test
    void elFinoGanaSiElPadreEstaEnteroCubierto() {
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(1, 0, 0, 0));

        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                in.add(LodSeccion.clave(0, dx, 0, dz));
            }
        }

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(4, out.size(), "los cuatro hijos de nivel 0 cubren el padre entero");
        assertFalse(out.contains(LodSeccion.clave(1, 0, 0, 0)), "y el padre sobra");
    }

    /** Un hermano que necesita el padre arrastra a TODOS: el area se dibuja entera a ese nivel. (o_-) */
    @Test
    void elPadreGanaASusHijosParciales() {
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(0, 0, 0, 0));
        in.add(LodSeccion.clave(0, 1, 0, 1));
        in.add(LodSeccion.clave(1, 0, 0, 0));

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(1, out.size(), "el padre tapa a los dos hijos");
        assertEquals(LodSeccion.clave(1, 0, 0, 0), out.get(0));
    }

    /** [DELTA] (2026-10-31) EL FINO GANA EN LOS DOS NIVELES: el abuelo y el padre sobran. (o_O) */
    @Test
    void elFinoGanaEnLosDosNiveles() {
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(2, 0, 0, 0));

        for (int dx = 0; dx < 4; dx++) {
            for (int dz = 0; dz < 4; dz++) {
                in.add(LodSeccion.clave(0, dx, 0, dz));
            }
        }

        for (int dx = 0; dx < 2; dx++) {
            for (int dz = 0; dz < 2; dz++) {
                in.add(LodSeccion.clave(1, dx, 0, dz));
            }
        }

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(16, out.size(), "los dieciseis nietos de nivel 0 cubren el area entera");
        assertFalse(out.contains(LodSeccion.clave(1, 0, 0, 0)), "y los hijos de nivel 1 sobran");
        assertFalse(out.contains(LodSeccion.clave(2, 0, 0, 0)), "y el abuelo tambien");
    }

    /** Un padre NO tapa a los hijos de OTRO padre: el corte es por area, no por nivel. (o_-) */
    @Test
    void unPadreNoTapaALoAjeno() {
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(1, 0, 0, 0));
        in.add(LodSeccion.clave(0, 2, 0, 0));   // hijo del padre (1,0,0), no del (0,0,0)

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(2, out.size(), "el nivel 1 de (0,0) no cubre la columna (2,0)");
        assertTrue(out.contains(LodSeccion.clave(1, 0, 0, 0)));
        assertTrue(out.contains(LodSeccion.clave(0, 2, 0, 0)));
    }

    /**
     * Coordenadas NEGATIVAS: el desplazamiento con signo tiene que seguir siendo floor. (x_x)
     *
     * <p>[DELTA] (2026-10-31) Con la regla nueva (el fino gana si el padre esta entero cubierto)
     * el padre NEGATIVO se va y quedan sus cuatro hijos: eso ES la prueba del agrupamiento, porque
     * si el `>> 1` no fuera floor el padre no reconoceria a sus hijos =&gt; se quedaria el padre y
     * los hijos se irian =&gt; el resultado seria 1 en vez de 4.</p>
     */
    @Test
    void lasCoordenadasNegativasSeAgrupanBien() {
        // (-1,-1) a nivel 0 cae bajo el padre (-1,-1) a nivel 1: -1 >> 1 == -1 (floor), no 0.
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(1, -1, 0, -1));

        for (int dx = -2; dx < 0; dx++) {
            for (int dz = -2; dz < 0; dz++) {
                in.add(LodSeccion.clave(0, dx, 0, dz));
            }
        }

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(4, out.size(), "los cuatro hijos negativos cubren el padre negativo entero");
        assertFalse(out.contains(LodSeccion.clave(1, -1, 0, -1)), "y el padre sobra");
    }

    /** El orden de entrada (de cerca a lejos) se respeta: el presupuesto gasta primero lo cercano. (o_-) */
    @Test
    void elOrdenDeCercaniaSeConserva() {
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(0, 0, 0, 0));
        in.add(LodSeccion.clave(0, 1, 0, 0));
        in.add(LodSeccion.clave(1, 2, 0, 0));
        in.add(LodSeccion.clave(2, 4, 0, 0));

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);

        assertEquals(4, out.size());
        assertEquals(LodSeccion.clave(0, 0, 0, 0), out.get(0), "el primero sigue primero");
        assertEquals(LodSeccion.clave(2, 4, 0, 0), out.get(3), "y el ultimo, ultimo");
    }

    /** La clave de una columna va y vuelve: nivel, X y Z, con signo. (^o^) */
    @Test
    void laClaveDeColumnaSeLeeEntera() {
        int[][] casos = {{0, 0, 0}, {1, -1, -1}, {2, 37, -1024}, {0, -524288, 524287}};

        for (int[] c : casos) {
            long k = LodSeccion.clave(c[0], c[1], 0, c[2]);

            assertEquals(c[0], LodSeccion.nivelDeClave(k), "nivel de " + c[0] + "/" + c[1]);
            assertEquals(c[1], LodSeccion.sxDeClave(k), "X de " + c[1]);
            assertEquals(c[2], LodSeccion.szDeClave(k), "Z de " + c[2]);
        }
    }

    /** Un plan vacio devuelve vacio y no revienta. (o_-) */
    @Test
    void planVacioNoRevienta() {
        assertTrue(FuenteAlmacen.cortar(new HashSet<Long>(), NIVEL_MAX).isEmpty());
    }

    /** Ninguna salida tiene ancestro ni descendiente dentro de la salida: el invariante, medido. (o_O) */
    @Test
    void laSalidaSiempreEsUnCorteValido() {
        // Un plan sucio a proposito: tres niveles mezclados en el mismo vecindario.
        Set<Long> in = new LinkedHashSet<>();
        in.add(LodSeccion.clave(2, 1, 0, 1));

        for (int dx = 2; dx < 6; dx++) {
            for (int dz = 2; dz < 6; dz++) {
                in.add(LodSeccion.clave(0, dx, 0, dz));
            }
        }

        in.add(LodSeccion.clave(1, 1, 0, 1));
        in.add(LodSeccion.clave(1, 0, 0, 0));
        in.add(LodSeccion.clave(0, 0, 0, 0));

        List<Long> out = FuenteAlmacen.cortar(in, NIVEL_MAX);
        Set<Long> salida = new HashSet<>(out);

        for (long k : out) {
            int lvl = LodSeccion.nivelDeClave(k);
            int sx = LodSeccion.sxDeClave(k);
            int sz = LodSeccion.szDeClave(k);

            for (int f = lvl + 1; f <= NIVEL_MAX; f++) {
                assertFalse(salida.contains(LodSeccion.clave(f, sx >> (f - lvl), 0, sz >> (f - lvl))),
                        "el nodo " + lvl + "/" + sx + "," + sz + " tiene un ancestro dibujado");
            }

            for (int f = 0; f < lvl; f++) {
                int dif = lvl - f;
                int lado = 1 << dif;

                for (int dx = 0; dx < lado; dx++) {
                    for (int dz = 0; dz < lado; dz++) {
                        long hijo = LodSeccion.clave(f, (sx << dif) + dx, 0, (sz << dif) + dz);

                        assertFalse(salida.contains(hijo),
                                "el nodo " + lvl + "/" + sx + "," + sz + " tiene un descendiente");
                    }
                }
            }
        }

        // Y nada se pierde: cada columna del plan esta cubierta por ALGUIEN de la salida. (o_-)
        for (long k : in) {
            int lvl = LodSeccion.nivelDeClave(k);
            int sx = LodSeccion.sxDeClave(k);
            int sz = LodSeccion.szDeClave(k);
            boolean cubierta = false;

            for (int f = lvl; f <= NIVEL_MAX && !cubierta; f++) {
                cubierta = salida.contains(LodSeccion.clave(f, sx >> (f - lvl), 0, sz >> (f - lvl)));
            }

            assertTrue(cubierta, "la columna " + lvl + "/" + sx + "," + sz + " quedo sin dibujar");
        }
    }
}
