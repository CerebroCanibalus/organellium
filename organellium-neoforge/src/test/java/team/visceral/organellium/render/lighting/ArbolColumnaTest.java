// [DELTA] (2026-11-16) - Module: neoforge
//
// LA PUERTA DEL CAMINO REAL: el barrido escribe una columna y el arbol solo se refresca con `columna`.
//
// POR QUE ESTA PUERTA: en la corrida `8a0e25c54` el log dijo `arbol nodos=0/5709` con `n=6258` en los
// buckets. O sea: las columnas tienen emisores y el arbol estaba VACIO. `centrar` corre al entrar (con
// los buckets aun vacios) y a partir de ahi solo se llama `columna` por columna; si ese camino no
// funciona, el arbol se queda a cero para siempre y la luz lejana es cero. Esta puerta lo fija ANTES de
// volver a correr. (x_x)
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ArbolColumnaTest {

    private static int packed(int lx, int ly, int lz, int nivel) {
        return lx | (lz << 4) | ((ly + LadderEmitters.Y_BIAS) << 8) | ((nivel & 15) << 24);
    }

    @BeforeEach
    void vacio() {
        ArbolLuz.vaciarTodo();
        for (int cz = -20; cz <= 20; cz++) {
            for (int cx = -20; cx <= 20; cx++) {
                LadderEmitters.columnaDePrueba(cx, cz, new int[0], new int[0], 0f, 0);
            }
        }
    }

    /**
     * EL CAMINO DE LA PARTIDA: `centrar` con todo vacio, despues el barrido escribe UNA columna y solo se
     * llama `columna`. El arbol tiene que encenderse.
     */
    @Test
    void unaColumnaQueLlegaDespuesDeCentrarEnciendeElArbol() {
        ArbolLuz.centrar(0, 0);
        assertEquals(0, ArbolLuz.nodosConLuz(), "al centrar con los buckets vacios no hay nada");

        // El barrido escribe la columna del chunk (5, 7) con una antorcha.
        LadderEmitters.columnaDePrueba(5, 7, new int[]{packed(3, 70, 4, 14)}, new int[]{0xFFAA33}, 0f, 0);
        ArbolLuz.columna(5, 7);

        assertTrue(ArbolLuz.nodosConLuz() > 0,
                "la columna (5,7) tiene una antorcha y el arbol sigue vacio: el camino `columna` no sirve");
        assertEquals(1, ArbolLuz.raicesConLuz(), "y tiene que salir UNA raiz");
        float esperado = PaseLuz.intensidadDeNivel(14);
        assertEquals(esperado, ArbolLuz.intensidadDe(4, 5 * 16 + 3, 7 * 16 + 4), 1e-4f,
                "la hoja tiene que llevar la intensidad de la antorcha");
        for (int nivel = 0; nivel < 4; nivel++) {
            float cols = ArbolLuz.LADOS[nivel] / 16f;
            float gx = (float) Math.floor(5 / cols);
            float gz = (float) Math.floor(7 / cols);
            assertTrue(ArbolLuz.intensidadDeGrupo(nivel, (int) gx, (int) gz) > 0f,
                    "el ancestro de nivel " + nivel + " no recibio la luz de su hoja");
        }
    }

    /** Y una columna en negativo (el mundo no empieza en 0). (o_-) */
    @Test
    void lasColumnasNegativasTambienCuentan() {
        ArbolLuz.centrar(0, 0);
        LadderEmitters.columnaDePrueba(-9, -4, new int[]{packed(0, 70, 0, 15)}, new int[]{0xFFFFFF}, 0f, 0);
        ArbolLuz.columna(-9, -4);
        // La ventana de la prueba llega a +-20, asi que -9,-4 esta dentro.
        assertTrue(ArbolLuz.intensidadDe(4, -9 * 16, -4 * 16) > 0f,
                "una columna con coordenadas negativas tiene que entrar en el arbol");
        assertTrue(ArbolLuz.raicesConLuz() > 0, "y dar una raiz");
    }
}
