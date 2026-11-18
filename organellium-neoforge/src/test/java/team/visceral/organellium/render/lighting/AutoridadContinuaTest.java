// [DELTA] (2026-11-17, noche 11) LA PUERTA DE LA AUTORIDAD CONTINUA DEL CAMPO.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **EL CAMPO CEDE DONDE NO APORTA, Y CEDE SUAVE — PERO NO APAGA LOS EMISORES DEBILES.**
 *
 * <p>EL PRIMER REPORTE: <i>"cuando hay varias luces en un lugar se bugea terriblemente, salen muchos
 * parches y no se ilumina correctamente"</i>. La autoridad del campo era el alfa del atlas: 0 o 255.
 * Eso daba dos sintomas con una sola causa: la frontera campo/vanilla era una superficie dura de un
 * bloque, y donde el emisor alcanza pero un muro lo tapa el `mix` borraba la luz de vanilla (parche
 * negro con el borde del RADIO del emisor, no el del muro).</p>
 *
 * <p>EL SEGUNDO REPORTE, que descubrio que la primera cura estaba mal calibrada: <i>"solo la luz
 * dinamica de la antorcha en la mano ilumina correctamente; la obsidiana llorosa o la linterna de
 * alma iluminan poquisimo"</i>. La rampa era `smoothstep(0, 0,30, luma)`, un umbral ABSOLUTO: una
 * linterna de alma (nivel 10) da 0,33 en su bloque, asi que a 5 bloques su autoridad caia a 0,28 y el
 * charco entero cedia a vanilla. La rampa estaba calibrada con una antorcha (nivel 14, 0,78 en el
 * centro) y no aguantaba emisores debiles.</p>
 *
 * <p>LA LEY (F17): {@code rampa = luma/(luma + 0,02)}. Mide cuanta SENAL hay, no cuanto brilla: vale 0
 * solo en 0 (el muro sigue cediendo) y no tiene umbral que un nivel bajo no pueda cruzar.
 * ESPEJO EXACTO de {@code orgRampaAutoridad} en `organellium_field.glsl`. (⌒‿⌒)</p>
 */
class AutoridadContinuaTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");
    private static final Path TERRENO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");

    /** El epsilon declarado en el include. */
    private static final double EPS = 0.02;

    /** La rampa tal cual el shader. (o_-) */
    private static double rampa(double luma) {
        return luma / (luma + EPS);
    }

    /** La luz de una muestra del SUELO de un emisor de nivel `nivel` a `dx` bloques, en 0..1. */
    private static double luzDelSuelo(int nivel, int dx) {
        return PaseLuz.brilloDeUnaFuente(PaseLuz.alcanceDe(nivel),
                PaseLuz.distanciaDelCharco(dx, -1, 0));
    }

    /**
     * **EL BUG DEL 18-11, EN NUMEROS.** Una linterna de alma (nivel 10) tiene que conservar la
     * autoridad en TODO su charco util; antes de la cura a 5 bloques le quedaba 0,28 y por eso "casi
     * no iluminaba". Y el borde real del alcance y la sombra siguen cediendo.
     */
    @Test
    void unEmisorDebilConservaLaAutoridadEnTodoSuCharco() {
        double centro10 = rampa(luzDelSuelo(10, 0));
        double a5 = rampa(luzDelSuelo(10, 5));
        double a9 = rampa(luzDelSuelo(10, 9));
        System.out.printf(Locale.ROOT,
                "[autoridad] nivel 10: centro=%.3f  a 5 bloques=%.3f  a 9=%.3f%n", centro10, a5, a9);

        assertTrue(centro10 > 0.90, "el centro de una linterna de alma manda (" + centro10 + ")");
        assertTrue(a5 > 0.80, "a 5 bloques TODAVIA manda: antes de F17 valia 0,28 y el charco"
                + " desaparecia (" + a5 + ")");
        // A 9 bloques la rampa vale ~0,47 y esta BIEN: ahi la luz del nivel 10 ya es 0,017 (menos de
        // 5/255), asi que la autoridad que quede es indiferente. Lo que no valia era que a 5 bloques
        // -con luz 0,11, perfectamente visible- la autoridad fuera 0,28.
        assertTrue(a9 > 0.40, "y en el ultimo escalon sigue habiendo senal (" + a9 + ")");

        // Y la antorcha sigue bien: no se ha arreglado una cosa rompiendo la otra.
        double centro14 = rampa(luzDelSuelo(14, 0));
        System.out.printf(Locale.ROOT, "[autoridad] nivel 14: centro=%.3f%n", centro14);
        assertTrue(centro14 > 0.90, "la antorcha conserva su centro (" + centro14 + ")");
    }

    /**
     * **EL MURO SIGUE CEDIENDO, que era el motivo de la rampa.** Sin luz propia la autoridad es 0 y
     * manda vanilla: el parche negro detras de un emisor tapado no puede volver.
     */
    @Test
    void sinLuzPropiaLaAutoridadEsCero() {
        assertEquals(0.0, rampa(0.0), 1e-12,
                "un emisor tapado por un muro no puede pintar negro encima de vanilla");
        assertTrue(rampa(0.005) < 0.25, "y una luz residual casi no manda");
        System.out.printf(Locale.ROOT, "[autoridad] sombra=%.4f  residual(0,005)=%.3f%n",
                rampa(0.0), rampa(0.005));
    }

    /** La rampa es MONOTONA: no puede haber un anillo con mas autoridad que el interior. */
    @Test
    void laRampaEsMonotonaDeCeroAlCentro() {
        for (int nivel : new int[]{5, 10, 14}) {
            double anterior = -1.0;
            for (int d = 14; d >= 0; d--) {
                double a = rampa(luzDelSuelo(nivel, d));
                assertTrue(a >= anterior - 1e-12,
                        "nivel " + nivel + " d=" + d + ": la autoridad baja hacia el centro ("
                                + a + " < " + anterior + ")");
                anterior = a;
            }
        }
    }

    /**
     * **LA COLA NO ENTRA EN LA BANDA DE TRANSICION.** Se suma con `1 - caja` (el alfa binario), NO con
     * `1 - cobertura`. Si entrara con la rampa, su color se sumaria donde el campo cede y volveria el
     * velo calido detras de la sombra. Es una puerta de TEXTO porque el defecto es una linea.
     */
    @Test
    void laColaUsaLaCajaBinariaYNoLaRampa() {
        for (Path p : new Path[]{TERRENO, FADE}) {
            String src = leer(p);
            // [DELTA] LUMINA 2.0 P1: la rampa de autoridad YA NO EXISTE (la autoridad es la ley).
            // Lo que se protege aqui es que la COLA siga usando la caja BINARIA y no la rampa.
            assertTrue(src.contains("float caja = step(0.5, fld.a);"),
                    p.getFileName() + ": la caja tiene que ser binaria (nivel > 0)");
            assertTrue(src.contains("cola * (1.0 - caja)"),
                    p.getFileName() + ": la cola se suma con el alfa binario, no con la cobertura");
            assertFalse(src.contains("cola * (1.0 - cobertura)"),
                    p.getFileName() + ": la cola NO puede usar la rampa (reabre el anillo de la noche 6)");
            assertFalse(src.contains("vec3 cobertura = vec3(clamp(fld.a, 0.0, 1.0));"),
                    p.getFileName() + ": la cobertura no puede volver a ser el alfa a secas");
        }
        String inc = leer(INCLUDE);
        assertTrue(inc.contains("ORG_AUTORIDAD_EPS = 0.02"),
                "el epsilon vive en el include, en un solo sitio");
        assertTrue(inc.contains("float orgRampaAutoridad(vec3 fldRgb)"),
                "y la rampa es UNA funcion, no una formula copiada en cada shader");
        assertFalse(inc.contains("ORG_AUTORIDAD_UMBRAL"),
                "el umbral absoluto de F16 se retiro: apagaba los emisores de nivel bajo");
    }

    /**
     * **EL MIX NO PUEDE SUMAR.** Con `c` en 0..1 el resultado esta entre los dos extremos: no hay
     * ninguna combinacion que de mas luz que la fuente. Asi suavizar la autoridad no resucita el
     * anillo brillante ni el "charco mas claro que su propia antorcha".
     */
    @Test
    void elMixPorAutoridadNuncaExcedeAlMayorDeLosDos() {
        double peor = 0.0;
        for (int v = 0; v <= 20; v++) {
            for (int p = 0; p <= 20; p++) {
                double van = v / 20.0;
                double pro = p / 20.0;
                for (int k = 0; k <= 100; k++) {
                    double c = k / 100.0;
                    double m = van * (1.0 - c) + pro * c;
                    peor = Math.max(peor, m - Math.max(van, pro));
                }
            }
        }
        System.out.printf(Locale.ROOT, "[autoridad] exceso maximo del mix sobre el mayor: %.3e%n", peor);
        assertTrue(peor < 1e-9, "el mix por autoridad no puede dar mas luz que la mayor de las dos leyes");
    }

    private static String leer(Path p) {
        try {
            return Files.readString(p);
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer " + p + ": " + e.getMessage(), e);
        }
    }
}
