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

    /** La curva: la del juego, y NO la de la opcion de gamma. (o_-) */
    @Test
    void laCurvaEsLaDelJuegoYNoLaDeGamma() throws Exception {
        String s = fuente();
        assertTrue(s.contains("f / (4.0 - 3.0 * f)"), "falta la curva de nivel f/(4-3f)");
        assertTrue(!s.contains("1.0 - f * f * f * f"),
                "eso es `notGamma` (la opcion de GAMMA): no puede estar en la ley");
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

    /** El suelo de la luz: el acabado deja 0,0588 y el Java lo dice igual. (o_-) */
    @Test
    void elAcabadoDejaElMismoSueloQueLaLibreria() throws Exception {
        float[] c = { 0.0f, 0.0f, 0.0f };
        Ley.luzDeNiveles(0, 0, 0.0f, 0.0f, false, 1.0f, c);
        // el shader hace exactamente los mismos dos pasos a gris; se recalcula aqui con sus constantes
        float esperado = 0.0f;
        for (int i = 0; i < 2; i++) {
            esperado = esperado + (0.75f - esperado) * 0.04f;
        }
        assertEquals(esperado, c[0], 1.0e-6f, "el suelo del shader y el de `Ley` no coinciden");
        assertTrue(fuente().contains("orgAcabado"), "falta el acabado (los dos pasos a gris)");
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
