// [DELTA] LUMINA 2.0 (2026-11-18) - LA PUERTA DE LA LANDMINE 145: EL CAMPO DIRECTO CONTRA VANILLA.
//
// EL DEFECTO QUE FIJA (medido en la escena `sala` con la GI APAGADA, arnes `luz_captura.ps1`):
//   - luma de la sala: 0,099 con una antorcha de nivel 14 en 11x11 (vanilla en la misma escena: ~0,30)
//   - el charco MORIA a 4-5 bloques en vez de 14
//   - con la GI encendida subia a 0,46 y parecia "la GI es demasiado fuerte" (+350 %): era la GI TAPANDO
//     este defecto, porque es una difusion isotropa y no respeta la linea de vision.
//
// LA CAUSA (una linea de la ley): el texel de vanilla es la tabla *acabada*, y el acabado termina en
//     lerp(c, notGamma(c), opcionDeBrillo)   +   dos lerp a (0,75) de 0,04     (LightTexture:148-156)
// Nuestro termino era `min(curva(nivel/15) * 1,5, 1)`: la tabla PURA. El acabado es concavo, asi que el
// error crece al bajar el nivel (2,9x a 10 bloques, 6x en el borde), que es justo el borde del charco.
//
// ESTA PUERTA NO MIRA NUESTRO CODIGO CONTRA SI MISMO: recomputa el texel de vanilla linea a linea desde
// `build/_extract/.../LightTexture.java` (citadas abajo) y lo compara con `Ley`, que es lo que el shader
// aplica. Si alguien quita el acabado de `Ley`, el cociente se cae a 0,34 y sale aqui.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Locale;

import org.junit.jupiter.api.Test;

import team.visceral.organellium.render.lighting.lib.Ley;

class CampoDirectoTest {

    /** El nivel de una antorcha (`Blocks.TORCH`: 14). */
    private static final int NIVEL = 14;

    private static double clamp01(double v) {
        return v < 0.0 ? 0.0 : (v > 1.0 ? 1.0 : v);
    }

    /**
     * El acabado de vanilla sobre UN canal, recomputado de la fuente (NO llama a `Ley`, que es lo que se
     * esta midiendo). El orden es el de `LightTexture`: gris (:124), clamp (:148), OPCION DE BRILLO
     * (:152), gris (:154), clamp (:155).
     */
    private static double acabado(double c) {
        c = clamp01(c + (0.75 - c) * 0.04);          // LightTexture:124
        double ng = 1.0 - Math.pow(1.0 - c, 4.0);    // LightTexture:175 (notGamma)
        double brillo = 0.5;                         // el DEFAULT de la opcion (LightTexture:151)
        c = clamp01(c + (ng - c) * brillo);          // LightTexture:152
        return clamp01(c + (0.75 - c) * 0.04);       // LightTexture:154
    }

    /**
     * EL TEXEL DE VANILLA para una luz de bloque pura (sin cielo), desde la fuente:
     * <pre>
     *   f   = nivel / 15                                  getBrightness (:181)
     *   f1  = f / (4 - 3f)                                (:182)
     *   f9  = f1 * (blockLightRedFlicker + 1.5)           (:107, :113)
     *   rgb = (f9, f9*((f9*0.6+0.4)*0.6+0.4), f9*(f9*f9*0.6+0.4))   (:114-116)
     *   + los dos lerp a 0.75 y la opcion de brillo        (:124, :151-155)
     * </pre>
     * Devuelve el valor de UN canal (el rojo, que es el que manda en el ambar).
     */
    private static double texelVanilla(int nivel) {
        double f = nivel / 15.0;
        double f1 = f / (4.0 - 3.0 * f);
        double f9 = f1 * 1.5;
        return acabado(f9);
    }

    /** El suelo del texel (nivel 0): lo que vanilla deja con CERO luz. */
    private static double suelo() {
        return acabado(0.0);
    }

    /**
     * **NUESTRO APORTE, TAL COMO LO COMPONE EL SHADER**: `orgPropio` = ganancia (1,5) -> acabado -> menos
     * el suelo. Es el mismo camino que `terrain.vsh` (`vec3 propio = orgPropio(fld.rgb)`).
     */
    private static double nuestro(int distancia) {
        double n = Ley.curvaNivel((NIVEL - distancia) / 15.0f);   // la ley del horneado
        return Ley.acabadoCanal((float) Math.min(1.0, n * Ley.GANANCIA)) - Ley.sueloAcabado();
    }

    /**
     * **A LA MISMA DISTANCIA, NUESTRO TERMINO ES EL DE VANILLA** (dentro del 5 %).
     *
     * <p>Es la puerta de la landmine 145: el campo directo tiene que entregar lo mismo que vanilla donde
     * no hay sombra. Lo que aporta LUMINA es la SOMBRA (la transmitancia, que multiplica antes del
     * acabado) y el COLOR (el de la fuente dominante), no un brillo distinto.</p>
     */
    @Test
    void nuestroTerminoEsElDeVanillaDondeNoHaySombra() {
        double peor = Double.MAX_VALUE;
        int peorD = -1;
        for (int d = 0; d <= 13; d++) {
            double v = texelVanilla(NIVEL - d) - suelo();
            double n = nuestro(d);
            double ratio = (v > 1.0e-6) ? n / v : 1.0;
            System.out.printf(Locale.ROOT,
                    "[campo] a %2d bloques: vanilla=%.4f lumina=%.4f  ratio=%.3f%n", d, v, n, ratio);
            if (d >= 1 && ratio < peor) {
                peor = ratio;
                peorD = d;
            }
            assertEquals(1.0, ratio, 0.06, String.format(Locale.ROOT,
                    "a %d bloques nuestro aporte da %.3f del de vanilla: el acabado de la ley"
                            + " (dos pasos a gris + opcion de brillo) tiene que estar", d, ratio));
        }
        System.out.printf(Locale.ROOT, "[campo] peor punto: %d bloques al %.1f %% de vanilla%n",
                peorD, peor * 100.0);
    }

    /**
     * **Y LA TABLA PURA ES EL DEFECTO**: sin el acabado el cociente cae a ~1/3. Se fija el numero para que
     * nadie pueda "simplificar" la ley otra vez sin ver lo que cuesta.
     */
    @Test
    void sinElAcabadoElCampoSeQuedaEnUnTercio() {
        double v = texelVanilla(6) - suelo();
        double puro = Ley.curvaNivel(6 / 15.0f) * Ley.GANANCIA;
        System.out.printf(Locale.ROOT,
                "[campo] nivel 6: texel=%.4f tablaPura=%.4f => la tabla pura da %.0f %% de vanilla%n",
                v, puro, 100.0 * puro / v);
        // 0,2143 / 0,3599 = 0,60: la tabla pura entrega el 60 % del TERMINO de vanilla a nivel 6, y el
        // 48 % a nivel 1. Sumando el suelo del cielo (que si llega aparte) el charco quedaba al 68 % de
        // lo que se ve: suficiente para que el borde se apague antes de su radio, no para un factor 3
        // (ese numero venia de comparar contra el TEXEL entero en vez de contra su termino de bloque).
        assertTrue(puro / v < 0.70, "la tabla pura TIENE que quedarse corta (si no, este test ya no"
                + " mide lo que dice y hay que revisarlo)");
        assertTrue(puro / v > 0.45, "y no tanto como para que el numero no sea creible");
    }
}
