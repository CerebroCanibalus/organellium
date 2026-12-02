// [DELTA] LUMINA PERF (2026-12-02) LA PUERTA DEL TOPE DE TARJETA DEL HORNEADO.
//
// QUE VIGILA: que el tope de secciones por frame se recorte cuando el TRAMO REAL del frame anterior
// dice que la tarjeta no da, y que nunca se quede en cero (la cola tiene que avanzar siempre).
//
// MEDIDO antes (`build/perfil/fuego-ab.log`, 01:21:45-01:21:59): con el tope en 8 el tramo del
// horneado fue 3,62 -> 9,96 -> 28,18 -> 64,98 ms y el frame 75,83 ms (13 fps). El reloj que
// racionaba medía el ENCOLADO de CPU (0,07 ms), no el coste real.
//
// POR QUE SE PUEDE PROBAR SIN GPU: `cabeEnLaTarjeta` es una funcion pura. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CabeEnLaTarjetaTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");

    /** El caso medido: 8 secciones costaron 65 ms con el objetivo en 1,5 => baja a UNA. (x_x) */
    @Test
    void conOchoSeccionesCarasBajaAUno() {
        assertEquals(1, OrganelliumField.cabeEnLaTarjeta(8, 65.0, 8, 1.5));
    }

    /** El caso sano (3,6 ms las 8): caben tres, no ocho. (o_-) */
    @Test
    void conSeccionesBaratasBajaProporcional() {
        assertEquals(3, OrganelliumField.cabeEnLaTarjeta(8, 3.6, 8, 1.5));
    }

    /** Nunca SUBE el tope: el presupuesto de la cola sigue mandando cuando la tarjeta va sobrada. (o_-) */
    @Test
    void noSubeElTopeQueYaHabia() {
        assertEquals(2, OrganelliumField.cabeEnLaTarjeta(2, 0.4, 2, 1.5));
    }

    /** Sin dato (campo dormido, marcas incompletas) no se toca nada. (o_-) */
    @Test
    void sinMedidaNoTocaNada() {
        assertEquals(8, OrganelliumField.cabeEnLaTarjeta(8, 0.0, 8, 1.5));
        assertEquals(8, OrganelliumField.cabeEnLaTarjeta(8, 65.0, 0, 1.5));
        assertEquals(8, OrganelliumField.cabeEnLaTarjeta(8, 65.0, 8, 0.0));
    }

    /** La puerta de texto: el tope de tarjeta tiene que estar ENGANCHADO en el horneado. (x_x) */
    @Test
    void elHorneadoUsaElTopeDeTarjeta() throws Exception {
        String src = Files.readString(CAMPO);
        assertTrue(src.contains("budget = ajustarPorTarjeta(budget);"),
                "bake() tiene que llamar ajustarPorTarjeta");
        assertTrue(src.contains("seccionesUltimoFrame = bakesEsteFrame;"),
                "sin el denominador, el tramo no se puede repartir por seccion");
    }
}
