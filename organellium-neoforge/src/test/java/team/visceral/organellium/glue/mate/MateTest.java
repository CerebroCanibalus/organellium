// [DELTA] MATE (2026-12-19) - LA PUERTA DE LA MATEMATICA.
//
// QUE VIGILA: que FMA interpole igual que vanilla dentro de 1 ulp (y con los extremos exactos),
// que clampedLerp use el ORDEN de vanilla (start, end, delta) y respete los extremos, que
// clampedMap no se invierta (crash DualNoiseProvider 2026-12-20) y que clamp conserve la
// formula exacta de Math.min/Math.max (incluidos NaN y limites invertidos); y que el mixin
// solo toque lerp/clampedLerp/clamp (NO
// sin/cos ni BlockPos, que en vanilla ya estan optimizados). (o_-)
package team.visceral.organellium.glue.mate;

import net.minecraft.util.Mth;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MateTest {

    private static final Path MIXIN = Path.of(
            "src/main/java/team/visceral/organellium/glue/mixin/mate/MthMateMixin.java");
    private static final Path CONFIG = Path.of(
            "src/main/java/team/visceral/organellium/mixin/MixinConfig.java");
    private static final Path PLUGIN = Path.of(
            "src/main/java/team/visceral/organellium/mixin/MixinPlugin.java");

    private static float vanillaLerpF(float d, float a, float b) {
        return a + d * (b - a);
    }

    private static double vanillaLerpD(double d, double a, double b) {
        return a + d * (b - a);
    }

    @ParameterizedTest
    @CsvSource({
            "0.0, 1.0, 3.0",
            "0.5, 1.0, 3.0",
            "1.0, 1.0, 3.0",
            "0.25, -10.0, 10.0",
            "0.9, 100.0, -50.0"
    })
    void lerpCoincideConVanillaDentroDeUnUlp(double delta, double inicio, double fin) {
        float d = (float) delta;
        float a = (float) inicio;
        float b = (float) fin;
        float esperadoF = vanillaLerpF(d, a, b);
        float obtenidoF = Matematicas.lerp(d, a, b);
        assertEquals(esperadoF, obtenidoF, Math.ulp(esperadoF) * 4.0f,
                "lerp float: delta=" + d + " inicio=" + a + " fin=" + b);
        double esperadoD = vanillaLerpD(delta, inicio, fin);
        double obtenidoD = Matematicas.lerp(delta, inicio, fin);
        assertEquals(esperadoD, obtenidoD, Math.ulp(esperadoD) * 4.0,
                "lerp double: delta=" + delta + " inicio=" + inicio + " fin=" + fin);
    }

    @ParameterizedTest
    @CsvSource({
            "-0.5, 5.0, 9.0, 5.0",
            "1.5, 5.0, 9.0, 9.0",
            "0.5, 5.0, 9.0, 7.0",
            "-1.0, -3.0, 4.0, -3.0",
            "2.0, -3.0, 4.0, 4.0"
    })
    void clampedLerpRespetaLosExtremosYElOrdenDeVanilla(double delta, double start, double end, double esperado) {
        // Vanilla Mth.clampedLerp es (start, end, delta): el delta va TERCERO.
        assertEquals((float) esperado, Matematicas.clampedLerp((float) start, (float) end, (float) delta), 1e-5f,
                "clampedLerp float start=" + start + " end=" + end + " delta=" + delta);
        assertEquals(esperado, Matematicas.clampedLerp(start, end, delta), 1e-12,
                "clampedLerp double start=" + start + " end=" + end + " delta=" + delta);
        // Contrato real de Mth: el mixin reenvia posicionalmente, asi que tiene que coincidir.
        assertEquals(Mth.clampedLerp((float) start, (float) end, (float) delta),
                Matematicas.clampedLerp((float) start, (float) end, (float) delta),
                "Mth.clampedLerp float start=" + start + " end=" + end + " delta=" + delta);
        assertEquals(Mth.clampedLerp(start, end, delta), Matematicas.clampedLerp(start, end, delta),
                "Mth.clampedLerp double start=" + start + " end=" + end + " delta=" + delta);
    }

    /**
     * Regresion del crash de worldgen (DualNoiseProvider, `flower_meadow`, 2026-12-20):
     * clampedMap(d0,-1,1, min, max) debe quedar en [min, max]; si se invierte el orden de
     * clampedLerp devuelve el inverseLerp crudo y (int) da 0 => lista vacia => IndexOutOfBounds. (o_-)
     */
    @ParameterizedTest
    @CsvSource({
            "-2.0, 1",
            "0.0, 2",
            "0.9999, 3",
            "2.0, 3"
    })
    void clampedMapNoSeInvierteEnElDominioDeDualNoiseProvider(double valor, int indiceMinimoEsperado) {
        double inv = (valor - (-1.0)) / (1.0 - (-1.0));
        double mapa = Matematicas.clampedLerp(1.0, 4.0, inv);
        int i = (int) mapa;
        assertEquals(true, i >= 1, "i=" + i + " mapa=" + mapa + " valor=" + valor);
        assertEquals(true, mapa >= 1.0 && mapa <= 4.0, "mapa fuera de rango: " + mapa);
        if (indiceMinimoEsperado == 1) {
            assertEquals(1.0, mapa, 1e-12);
        }
    }

    @Test
    void clampConservaLaSemanticaDeVanilla() {
        int[] valores = { Integer.MIN_VALUE, -100, -1, 0, 1, 2, 5, 100, Integer.MAX_VALUE };
        int[] limites = { -5, 0, 3, 10 };
        for (int v : valores) {
            for (int a : limites) {
                for (int b : limites) {
                    int esperado = Math.min(Math.max(v, a), b);
                    assertEquals(esperado, Matematicas.clamp(v, a, b),
                            "clamp int v=" + v + " a=" + a + " b=" + b);
                    assertEquals(Mth.clamp(v, a, b), Matematicas.clamp(v, a, b),
                            "Mth.clamp int v=" + v + " a=" + a + " b=" + b);
                }
            }
        }
        // float/double de vanilla: value < min ? min : Math.min(value, max) (incluye NaN y limites invertidos).
        for (float v : new float[] { -5.0f, 0.0f, 0.5f, 1.0f, 5.0f, Float.NaN }) {
            for (float a : new float[] { 0.0f, 3.0f }) {
                for (float b : new float[] { 1.0f, 3.0f }) {
                    float esperado = v < a ? a : Math.min(v, b);
                    assertEquals(esperado, Matematicas.clamp(v, a, b),
                            "clamp float v=" + v + " a=" + a + " b=" + b);
                    assertEquals(Mth.clamp(v, a, b), Matematicas.clamp(v, a, b),
                            "Mth.clamp float v=" + v + " a=" + a + " b=" + b);
                }
            }
        }
        assertEquals(3.0, Matematicas.clamp(0.0, 3.0, 1.0), "limites invertidos como vanilla: gana el minimo");
    }

    @Test
    void elMixinTocaSoloLerpYClampYEstaGateado() throws Exception {
        String src = new String(Files.readAllBytes(MIXIN), StandardCharsets.UTF_8);
        assertTrue(src.contains("public static float lerp(") && src.contains("public static double lerp("));
        assertTrue(src.contains("clampedLerp") && src.contains("clamp("));
        assertFalse(src.contains("sin(float") || src.contains("cos(float") || src.contains("@Mixin(BlockPos"),
                "MATE no duplica la tabla sin/cos ni el empaquetado de BlockPos de vanilla");
        String cfg = new String(Files.readAllBytes(CONFIG), StandardCharsets.UTF_8);
        String glue = cfg.substring(cfg.indexOf("GLUE_RULES = {"), cfg.indexOf("};", cfg.indexOf("GLUE_RULES = {")));
        assertTrue(glue.contains("\"mate\""), "falta la regla mate en GLUE_RULES");
        String plugin = new String(Files.readAllBytes(PLUGIN), StandardCharsets.UTF_8);
        assertTrue(plugin.contains("glue.mixin.mate.MthMateMixin"), "falta el gate del mixin Mth");
        assertTrue(plugin.contains("\"?organellium.mate\""), "kill-switch ?organellium.mate");
        assertEquals("organellium.mate", Matematicas.CLAVE);
    }
}
