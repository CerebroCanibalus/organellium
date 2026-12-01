// [DELTA] LUMINA 2.0 (2026-11-18) - puerta del ESPEJO DE LA LEY (GLSL contra Java).
//
// `organellium_ley.glsl` es el espejo de `lib/Ley.java`. Esta puerta fija las constantes y las expresiones
// que la ley necesita: si alguien toca una en un lado y no en el otro, sale aqui y no al mirar una captura.
//
// Las constantes se comparan contra `Ley` (no contra numeros escritos aqui): la referencia es el Java.
package team.visceral.organellium.render.lighting.lib;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import org.junit.jupiter.api.Test;

class LeyGlslTest {

    private static final Path GLSL = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_ley.glsl");

    private static String fuente() throws Exception {
        return Files.readString(GLSL);
    }

    /** Las constantes del shader son las de `Ley.java`, al bit. (o_-) */
    @Test
    void lasConstantesSonLasDeLaLibreria() throws Exception {
        String s = fuente();
        assertTrue(s.contains("#define ORG_LEY_NIVEL_MAX " + Ley.NIVEL_MAX),
                "el nivel maximo del shader no es el de `Ley`");
        assertTrue(s.contains("#define ORG_LEY_GANANCIA " + texto(Ley.GANANCIA)),
                "la ganancia del shader no es la de `Ley`: " + texto(Ley.GANANCIA));
        assertTrue(s.contains("#define ORG_LEY_DESATURACION " + texto(Ley.DESATURACION)),
                "la desaturacion del shader no es la de `Ley`: " + texto(Ley.DESATURACION));
    }

    /**
     * La curva del juego `f/(4-3f)` Y la de la OPCION DE BRILLO `notGamma`, que son DOS COSAS DISTINTAS.
     *
     * <p>[DELTA] LUMINA 2.0 (2026-11-18): esta puerta exigia lo contrario -que `1-(1-f)^4` NO estuviera en
     * la ley- y ese "no puede estar" costo un factor 3. Vanilla no entrega al shader la tabla pura:
     * entrega la tabla <b>acabada</b>, y el acabado termina en {@code lerp(c, notGamma(c), brillo)}
     * (`LightTexture:151-155`). La curva de nivel sigue siendo `f/(4-3f)`; la de brillo se aplica
     * ENCIMA. Las dos tienen que estar, cada una en su sitio. (x_x)</p>
     */
    @Test
    void laCurvaDelJuegoYLaDeLaOpcionDeBrilloEstanLasDos() throws Exception {
        String s = fuente();
        assertTrue(s.contains("f / (4.0 - 3.0 * f)"), "falta la curva de nivel f/(4-3f)");
        assertTrue(s.contains("1.0 - f * f * f * f"),
                "falta `notGamma` (la opcion de BRILLO, LightTexture:175): sin ella la ley termina dos"
                        + " pasos antes que el texel y el error crece al bajar el nivel (2,9x a 10 bloques"
                        + " de una antorcha, medido en la escena `sala`)");
        assertTrue(s.contains("#define ORG_LEY_BRILLO " + texto(Ley.BRILLO)),
                "la opcion de brillo del shader no es la de `Ley`");
        // y la de brillo NO puede aplicarse antes de la rampa ambar: el orden es rampa -> acabado
        assertTrue(s.indexOf("orgBloqueAmbar") < s.indexOf("orgAcabadoBrillo"),
                "el acabado va DESPUES de la rampa ambar (primero se compone la luz, luego se acaba)");
    }

    /** La rampa ambar del bloque y el color del cielo, con sus coeficientes. (o_-) */
    @Test
    void laRampaAmbarYElCieloEstanCompletos() throws Exception {
        String s = fuente();
        assertTrue(s.contains("vec3 orgBloqueAmbar"), "falta la rampa ambar: la luz de bloque no es blanca");
        assertTrue(s.contains("* 0.6 + 0.4"), "faltan los coeficientes 0,6/0,4 de la rampa");
        assertTrue(s.contains("v * (v * v * 0.6 + 0.4)"), "falta el canal azul de la rampa");
        assertTrue(s.contains("0.35 * (1.0 - f)"), "falta la mezcla a blanco del cielo (0,35)");
        assertTrue(s.contains("skyDarken * 0.95 + 0.05"), "falta el factor de sol (0,95/0,05)");
    }

    /** La oclusion es lo UNICO nuestro y solo puede tocar el termino de bloque. (o_-) */
    @Test
    void laOclusionSoloEntraEnElTerminoDeBloque() throws Exception {
        String s = fuente();
        int f9 = s.indexOf("float f9 =");
        int f8 = s.indexOf("float f8 =");
        assertTrue(f9 > 0 && f8 > 0, "faltan los dos terminos de la composicion");
        String lineaF9 = s.substring(f9, s.indexOf(';', f9));
        String lineaF8 = s.substring(f8, s.indexOf(';', f8));
        assertTrue(lineaF9.contains("occlusion"), "la oclusion tiene que entrar en el bloque");
        assertTrue(!lineaF8.contains("occlusion"), "la oclusion NO puede tocar el cielo");
    }

    /**
     * El SUELO de la luz: el acabado deja 0,0588 tras los dos pasos a gris y <b>0,0995</b> (25/255)
     * con la opcion de brillo. El segundo es el que se ve (y el que nuestro aporte RESTA, porque ya viaja en el
     * termino de cielo del lightmap).
     */
    @Test
    void elAcabadoDejaElMismoSueloQueLaLibreria() throws Exception {
        float[] c = { 0.0f, 0.0f, 0.0f };
        Ley.luzDeNiveles(0, 0, 0.0f, 0.0f, false, 1.0f, c);
        // el shader hace exactamente los mismos pasos; se recalcula aqui con sus constantes
        float c1 = 0.0f + (0.75f - 0.0f) * Ley.DESATURACION;
        float ng = 1.0f - (1.0f - c1) * (1.0f - c1) * (1.0f - c1) * (1.0f - c1);
        float c2 = c1 + (ng - c1) * Ley.BRILLO;
        float esperado = c2 + (0.75f - c2) * Ley.DESATURACION;
        assertEquals(esperado, c[0], 1.0e-6f, "el suelo del shader y el de `Ley` no coinciden");
        assertEquals(0.0995f, c[0], 2.0e-4f, "y es 0,0995 con la opcion de brillo por defecto (el 0,0588"
                + " de los dos pasos a gris es ANTES de la opcion: ese era el numero de antes)");
        assertTrue(fuente().contains("orgAcabado"), "falta el acabado (los dos pasos a gris)");
        assertTrue(fuente().contains("vec3 orgAcabadoBrillo"), "falta el acabado CON la opcion de brillo");
        // y el literal del suelo del GLSL es el que calcula `Ley`
        assertTrue(fuente().contains("#define ORG_LEY_SUELO " + texto(0.0995f)),
                "el `ORG_LEY_SUELO` del shader no es el que da `Ley.sueloAcabado()`");
        assertEquals(0.0995f, Ley.sueloAcabado(), 2.0e-4f, "`Ley.sueloAcabado()` tiene que dar 0,0995");
    }

    /** El GLSL tiene guarda de include: no puede duplicarse al incluirlo dos veces. (o_-) */
    @Test
    void laCabeceraTieneGuarda() throws Exception {
        String s = fuente();
        assertTrue(s.contains("#ifndef ORG_LEY_GLSL"), "falta la guarda del include");
        assertTrue(s.contains("#endif"), "falta el cierre de la guarda");
    }

    private static String texto(float v) {
        String t = String.format(Locale.ROOT, "%.4f", v);
        while (t.contains(".") && (t.endsWith("0"))) {
            t = t.substring(0, t.length() - 1);
        }
        return t.endsWith(".") ? t.substring(0, t.length() - 1) : t;
    }
}
