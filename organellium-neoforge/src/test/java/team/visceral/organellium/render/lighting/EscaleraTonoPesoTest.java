// [DELTA] LUMINA 2.0 (2026-11-19) - Module: neoforge
//
// LA PUERTA DEL TONO LEJANO: EL PESO DE LA INTERPOLACION ES LA MAGNITUD.
//
// POR QUE EXISTE: el kernel de la escalera escribe BLANCO en una celda sin fuente (es el neutro que no
// debe tinir), y el muestreo bilineal promediaba esa celda blanca con el mismo peso que una naranja. Con
// una fuente aislada (1 celda encendida de 4) el tono se iba al blanco => "a la lejania se pierde el
// color" (el reporte del General del 19-11). La regla es que una celda que no aporta luz no aporta color.
//
// El defecto vive en GLSL y no hay GPU en el flujo de verificacion, asi que la puerta hace dos cosas:
//   1) fija el CONTRATO en el fuente (si alguien vuelve al promedio plano, esto falla);
//   2) comprueba la ARITMETICA del caso documentado (antorcha + 3 celdas vacias) para que el numero que
//      dice el comentario del shader no sea inventado. Un comentario que miente es peor que ninguno.
//
// ASCII puro. (x_x)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class EscaleraTonoPesoTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");

    /** La luminancia que usa `orgTinte` (LADDER_LUM). */
    private static final double LR = 0.2126;
    private static final double LG = 0.7152;
    private static final double LB = 0.0722;

    /**
     * El espejo de `orgTinte(hue, 0.8)`: se divide el tono por su luminancia (suelo 0,5) y se mezcla con
     * blanco al 80 %. Lo unico que se comprueba aqui es el CROMA del resultado (max-min)/max, que es lo
     * que el jugador llama "color".
     */
    private static double cromaTrasTinte(double[] hue) {
        double lum = Math.max(LR * hue[0] + LG * hue[1] + LB * hue[2], 0.5);
        double[] out = new double[3];
        for (int i = 0; i < 3; i++) {
            out[i] = 1.0 + 0.8 * (hue[i] / lum - 1.0);
        }
        double mx = Math.max(out[0], Math.max(out[1], out[2]));
        double mn = Math.min(out[0], Math.min(out[1], out[2]));
        return (mx - mn) / mx;
    }

    @Test
    void elTonoSePonderaPorLaMagnitudYNoPorElPesoGeometrico() throws Exception {
        String src = Files.readString(INCLUDE);
        assertTrue(src.contains("tono += (w * mi) * (vec3(t.rgb) / 255.0);"),
                "el tono de la celda tiene que pesar `w * magnitud`: una celda vacia (mag 0, tono BLANCO)"
                        + " no puede lavar el color de la que si ilumina");
        assertTrue(src.contains("peso += w * mi;"),
                "y el denominador tiene que ser el MISMO peso (si no, el cociente no normaliza)");
        assertFalse(src.contains("peso += w;"),
                "ese es el promedio geometrico viejo: cuenta las celdas vacias como si tuvieran color");
    }

    @Test
    void laAntorchaAisladaNoSeLavaHastaElBlanco() {
        double[] antorcha = {1.0, 0.62, 0.12};
        // (a) EL DEFECTO: 1 celda naranja + 3 blancas, promedio plano.
        double[] lavado = new double[3];
        for (int i = 0; i < 3; i++) {
            lavado[i] = 0.25 * antorcha[i] + 0.75 * 1.0;
        }
        // (b) LA REGLA: pesando por magnitud y con las tres vacias a 0, el tono es el de la antorcha.
        double cromaLavado = cromaTrasTinte(lavado);
        double cromaBueno = cromaTrasTinte(antorcha);
        assertTrue(cromaLavado < 0.21,
                "el promedio plano tiene que salir casi gris (medido 0,18); salio " + cromaLavado);
        assertTrue(cromaBueno > 0.70,
                "la antorcha sola tiene que conservar su naranja (medido 0,75); salio " + cromaBueno);
        assertTrue(cromaBueno / cromaLavado > 3.5,
                "la regla tiene que comprar 4x de color, no un 10 % (medido 4,2x); salio "
                        + (cromaBueno / cromaLavado));
    }

    @Test
    void sinNingunAporteElTonoSigueSiendoNeutroYNoTine() throws Exception {
        String src = Files.readString(INCLUDE);
        // El camino sin aporte devuelve BLANCO (neutro) y conserva la magnitud que haya (0 en la practica):
        // si devolviera un color, una celda vacia tiniria el terreno de vanilla.
        assertTrue(src.contains("return vec4(1.0, 1.0, 1.0, mag);"),
                "sin aporte: tono neutro y la magnitud tal cual (no inventar color)");
    }
}
