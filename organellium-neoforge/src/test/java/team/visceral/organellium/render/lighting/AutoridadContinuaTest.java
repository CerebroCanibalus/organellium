// [DELTA] LUMINA 2.0 P1 (2026-11-18) LA PUERTA DE LA AUTORIDAD, EN SU FORMA DE LUMINA 2.0.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **EL CAMPO CEDE DONDE NO APORTA, Y CEDE SUAVE - PERO NO APAGA LOS EMISORES DEBILES.**
 *
 * <p>La autoridad del campo se midio de tres maneras y las tres tenian un defecto:</p>
 * <ol>
 *   <li>el ALFA BINARIO del atlas (0 o 255): frontera de un bloque y parche negro donde un muro tapa;</li>
 *   <li>`smoothstep(0, 0,30, LUMA)`: un umbral ABSOLUTO, calibrado con una antorcha, que apagaba los
 *       emisores de nivel bajo (la linterna de alma "iluminaba poquisimo");</li>
 *   <li>`luma/(luma + 0,02)`: medía cuanta senal hay, pero al ceder en el muro (luma 0 => autoridad 0)
 *       **volvia a borrar la sombra** -el mismo defecto del `max`-, porque el muro es justo donde
 *       queremos que nuestro campo mande y diga "aqui no llega".</li>
 * </ol>
 *
 * <p>LA FORMA DE LUMINA 2.0: la autoridad es una rampa sobre el NIVEL, no sobre el brillo.
 * `autoridad = smoothstep(0, 0,10, nivel/15)`: vale 0 solo cuando NO hay emisor que alcance (nivel 0),
 * llega a 1 a nivel 1,5, no tiene umbral que un emisor debil no pueda cruzar, y **un muro tapado
 * conserva el nivel** (la cobertura se marca ANTES del march de oclusion), asi que la sombra sigue
 * siendo nuestra. ESPEJO del texto de `terrain.vsh` / `terrain_fade.vsh`.</p>
 */
class AutoridadContinuaTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");
    private static final Path TERRENO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");
    private static final Path TERRENO_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh");
    private static final Path FADE_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.fsh");

    /** La rampa de nivel, tal cual el shader. (o_-) */
    private static double autoridad(double nivelN) {
        double t = Math.max(0.0, Math.min(1.0, (nivelN - 0.0) / (0.10 - 0.0)));
        return t * t * (3.0 - 2.0 * t);
    }

    /** El nivel (0..1) que deja un emisor de `nivel` a `dx` bloques sobre el suelo. */
    private static double nivelDelSuelo(int nivel, int dx) {
        double alcance = PaseLuz.alcanceDe(nivel);
        double dist = PaseLuz.distanciaDelCharco(dx, -1, 0);
        return Math.max(0, alcance - dist) / 15.0;
    }

    /**
     * **EL BUG DEL 18-11, EN NUMEROS.** Una linterna de alma (nivel 10) tiene que conservar la
     * autoridad en TODO su charco util; con la rampa sobre la luma a 5 bloques le quedaba 0,28.
     */
    @Test
    void unEmisorDebilConservaLaAutoridadEnTodoSuCharco() {
        double centro10 = autoridad(nivelDelSuelo(10, 0));
        double a5 = autoridad(nivelDelSuelo(10, 5));
        double a9 = autoridad(nivelDelSuelo(10, 9));
        System.out.printf(Locale.ROOT,
                "[autoridad] nivel 10: centro=%.3f  a 5 bloques=%.3f  a 9=%.3f%n", centro10, a5, a9);

        assertTrue(centro10 > 0.99, "el centro de una linterna de alma manda (" + centro10 + ")");
        assertTrue(a5 > 0.99, "a 5 bloques TODAVIA manda: con la rampa de luma valia 0,28 y el"
                + " charco desaparecia (" + a5 + ")");
        assertTrue(a9 > 0.70, "y en el ultimo escalon sigue habiendo autoridad (" + a9 + ")");

        // Y la antorcha sigue bien: no se ha arreglado una cosa rompiendo la otra.
        double centro14 = autoridad(nivelDelSuelo(14, 0));
        System.out.printf(Locale.ROOT, "[autoridad] nivel 14: centro=%.3f%n", centro14);
        assertTrue(centro14 > 0.99, "la antorcha conserva su centro (" + centro14 + ")");
    }

    /** **FUERA DEL ALCANCE LA AUTORIDAD ES CERO**: ahi manda vanilla, exacto a 1 bloque. */
    @Test
    void fueraDelAlcanceLaAutoridadEsCero() {
        assertEquals(0.0, autoridad(0.0), 1e-12,
                "sin emisor que alcance no hay autoridad: la luz la pone vanilla");
        assertTrue(autoridad(0.02) < 0.25, "y un nivel residual casi no manda");
        System.out.printf(Locale.ROOT, "[autoridad] nivel 0=%.4f  nivel 0,02=%.3f%n",
                autoridad(0.0), autoridad(0.02));
    }

    /**
     * **LA SOMBRA SIGUE SIENDO NUESTRA.** El muro NO baja el nivel: el horneado marca la cobertura
     * ANTES del march de oclusion, asi que detras de un muro la autoridad sigue siendo 1 y el brillo
     * que se compone es el del campo (0). Ese es el contrato que la rampa sobre la LUMA rompia.
     */
    @Test
    void elMuroNoCedeLaAutoridadPorqueElNivelSeMarcaAntesDeLaOclusion() throws Exception {
        String kernel = Files.readString(Path.of(
                "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh"));
        int cobertura = kernel.indexOf("maxNivel = max(maxNivel, w);");
        int oclusion = kernel.indexOf("orgTransmitencia255(ep, blk");
        assertTrue(cobertura > 0 && oclusion > 0, "las dos piezas tienen que estar en el kernel");
        assertTrue(cobertura < oclusion,
                "el NIVEL (el alfa) se marca ANTES de la transmitancia: si fuera despues, un muro"
                        + " dejaria la muestra sin autoridad y la luz de vanilla volveria a pintar"
                        + " detras de la sombra");
    }

    /** La rampa es MONOTONA: no puede haber un anillo con mas autoridad que el interior. */
    @Test
    void laRampaEsMonotonaDeCeroAlCentro() {
        for (int nivel : new int[]{5, 10, 14}) {
            double anterior = -1.0;
            for (int d = 14; d >= 0; d--) {
                double a = autoridad(nivelDelSuelo(nivel, d));
                assertTrue(a >= anterior - 1e-12,
                        "nivel " + nivel + " d=" + d + ": la autoridad baja hacia el centro ("
                                + a + " < " + anterior + ")");
                anterior = a;
            }
        }
    }

    /**
     * **[DELTA] S3 (2026-11-20) LA AUTORIDAD SIGUE SIENDO UNA RAMPA SOBRE EL NIVEL.**
     *
     * <p>Sobrevive al borrado de la cola porque no era de la cola: es la regla que decide si manda
     * nuestro volumen (`autoridad = 1`) o la luz de bloque de vanilla (`0`). Los dos vertices tienen
     * que decir lo mismo o el terreno y su version con fade se separan en el borde de la caja.</p>
     */
    @Test
    void laAutoridadEsUnaRampaSobreElNivelEnLosDosVertices() throws Exception {
        for (Path p : new Path[]{TERRENO, FADE}) {
            String src = leer(p);
            assertTrue(src.contains("smoothstep(0.0, 0.10, nivelN)"),
                    p.getFileName() + ": la autoridad es la rampa sobre el NIVEL (no sobre la luma:"
                            + " un muro tapado conserva el nivel y su sombra sigue siendo nuestra)");
        }
    }

    /**
     * **[DELTA] S3 (2026-11-20) Y LA ESCALERA NO HA VUELTO POR LA PUERTA DE ATRAS.**
     *
     * <p>Se borro entera (pase, registro de emisores, arbol, cache, alturas) y su sustituto es la caja
     * a 1 muestra por bloque. Si alguien reintroduce un `orgColaLuz` o un `vColaE` en los shaders de
     * terreno, este test lo dice en vez de dejar que la luz lejana se sume dos veces.</p>
     */
    @Test
    void losShadersDeTerrenoNoTienenCola() throws Exception {
        for (Path p : new Path[]{TERRENO, FADE, TERRENO_FSH, FADE_FSH}) {
            String src = leer(p);
            for (String prohibido : new String[]{"vColaE", "vColaTone", "orgColaLuz(", "orgColaDir(",
                    "orgColaRgb(", "LADDER_COLA_MAX", "ORG_COLA_AMBIENTE"}) {
                assertFalse(src.contains(prohibido),
                        p.getFileName() + ": la cola se borro en S3 (" + prohibido + ")");
            }
        }
        String inc = leer(INCLUDE);
        for (String prohibido : new String[]{"vec4 orgColaLuz(", "vec3 orgColaDir(",
                "vec3 orgColaRgb(", "orgLadderSample(", "LADDER_DIR_BASE", "LADDER_GRID"}) {
            assertFalse(inc.contains(prohibido),
                    "organellium_field.glsl: la cola se borro en S3 (" + prohibido + ")");
        }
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
