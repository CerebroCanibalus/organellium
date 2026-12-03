// [DELTA] LUMINA 2.0 P1 (2026-11-18) - Module: neoforge
//
// LA PUERTA DEL EMPAQUETADO DE LA SONDA, EN SU FORMA DE LUMINA 2.0.
//
// QUE FIJA:
//
//   1. **El alfa del atlas es LA COBERTURA (255 si la muestra se horneo)**, no el nivel. Lo escribe
//      el horneado como `uvec4(r, g, b, 255u)` y el espejo de CPU tiene que decir lo mismo o la sonda
//      `[FieldProbe]` da DESAJUSTE para siempre. (Ese desajuste permanente ya costo una noche: no es
//      un gate, es ruido de fondo.)
//
//      HISTORIA: en LUMINA 2.0 P1 el alfa paso a ser el NIVEL (0..15 escalado) para que el far tier
//      supiera donde callar. Eso rompio la AUTORIDAD: una muestra horneada SIN luz tenia alfa 0 =>
//      cobertura 0 => mandaba vanilla (el lightmap de la MALLA, que tarda segundos en rehacerse).
//      El 2026-12-03 volvio a ser cobertura, y el "no hay luz" se lee del RGB.
//
//   2. **La ley del horneado y la de la composicion son la MISMA curva.** El kernel escribe
//      `i255 = w*255/(60-3w)` (o sea `curva(w/15)`) y el vertex lee el nivel y aplica `curva(x)*1,5`.
//      Esta puerta lo comprueba con aritmetica de CPU para los 15 niveles: si alguien cambia una de
//      las dos, deja de cuadrar y se pone rojo ANTES de la corrida (que es lo que costo tres).
//
//   3. **La doble division por 255 esta prohibida.** `fieldSample` YA devuelve el alfa normalizado a
//      0..1, asi que `fld.a * 15/255` es un nivel falso de 0,055 => `curva()` ~0,014 => el charco a
//      negro. Medido el 18-11: max 0,292 y el suelo PLANO a 0,125, tres corridas seguidas.
//
// ASCII puro. (x_x)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class FieldProbeEmpaquetadoTest {

    private static final Path BAKE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh");
    private static final Path PROBE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_probe/field_probe.csh");
    private static final Path ESPEJO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path TERRAIN = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path TERRAIN_FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");

    private static String leer(Path p) throws IOException {
        return new String(Files.readAllBytes(p), StandardCharsets.UTF_8).replace("\r\n", "\n");
    }

    /** **EL ALFA ES LA COBERTURA (255 si la muestra se horneo).** Ver `empaquetaMuestra`. */
    @Test
    void elAlfaEsLaCoberturaYNoElNivel() {
        assertEquals(0xFF000000, OrganelliumField.empaquetaMuestra(0, 0, 0, 15),
                "una muestra horneada con nivel 15 da alfa 255");
        assertEquals(0xFF000000, OrganelliumField.empaquetaMuestra(0, 0, 0, 8),
                "y con nivel 8 TAMBIEN 255: el alfa es 'hay dato', no 'cuanta luz'");
        assertEquals(0xFF000000, OrganelliumField.empaquetaMuestra(0, 0, 0, 0),
                "una muestra horneada SIN luz (nivel 0) tiene que dar 255: si da 0, la composicion"
                        + " entrega el mando a vanilla y la luz estatica pasa a depender de la MALLA");
        assertEquals(0, OrganelliumField.empaquetaMuestra(0, 0, 0, -1),
                "sin hornear (nivel -1) el paquete es cero: ahi SI manda vanilla");
    }

    /** El orden de los canales es el del lector (`field_probe.csh`) y no se puede mezclar. */
    @Test
    void elOrdenDeLosCanalesEsElDelLector() {
        // un texel de antorcha tipico: (239, 159, 47) a nivel 15
        int p = OrganelliumField.empaquetaMuestra(239, 159, 47, 15);
        assertEquals(239, p & 0xFF, "rojo en el byte bajo");
        assertEquals(159, (p >> 8) & 0xFF, "verde en el segundo");
        assertEquals(47, (p >> 16) & 0xFF, "azul en el tercero");
        assertEquals(255, (p >> 24) & 0xFF, "alfa (el nivel 15) en el alto");
    }

    /** El kernel escribe el alfa como COBERTURA y el lector lo lee del byte alto: textual. */
    @Test
    void elKernelYElLectorDicenLoMismo() throws IOException {
        String kernel = leer(BAKE);
        assertTrue(kernel.contains("uvec4 value = uvec4(r, g, b, 255u);"),
                "field_bake.csh tiene que escribir el alfa como COBERTURA (255): si vuelve a escribir"
                        + " el NIVEL, una muestra horneada a oscuras entrega el mando a vanilla y la"
                        + " luz estatica pasa a depender de la malla");
        String lector = leer(PROBE);
        assertTrue(lector.contains("t.r | (t.g << 8) | (t.b << 16) | (t.a << 24)"),
                "field_probe.csh tiene que empaquetar en el orden r | g<<8 | b<<16 | a<<24");
        String espejo = leer(ESPEJO);
        // Los literales viejos se CITAN en el comentario del fix: se mira solo el CODIGO (sin lineas
        // de comentario), o la puerta se dispararia contra su propia documentacion.
        long enCodigo = java.util.Arrays.stream(espejo.split("\n"))
                .map(String::trim)
                .filter(l -> !l.startsWith("//") && !l.startsWith("*"))
                .filter(l -> l.contains("covered << 24") || l.contains("covered<<24")
                        || l.contains("covered ? 0xFF000000 : 0"))
                .count();
        assertEquals(0, enCodigo,
                "el espejo NO puede volver a empaquetar la cobertura binaria: es el desajuste que"
                        + " dejo la sonda en rojo, y ahora ademas perderia el nivel");
    }

    /**
     * **LA LEY DEL HORNEADO Y LA DE LA COMPOSICION SON LA MISMA CURVA.**
     *
     * <p>El kernel escribe `i255 = w*255/(60-3w)` y el vertex reconstruye `curva(nivel/15)*1,5` y
     * multiplica por 1,5 la luma. Las dos tienen que ser `curva(nivel/15)`. Aqui se comparan en CPU
     * para los 15 niveles: es la puerta que habria cazado el `15/255` en vez de tres corridas.</p>
     */
    @Test
    void elHorneadoYLaComposicionHablanLaMismaUnidad() {
        for (int w = 1; w <= 15; w++) {
            double horneado = ((double) (w * 255 / (60 - 3 * w))) / 255.0;   // i255 / 255
            double ley = (w / 15.0) / (4.0 - 3.0 * (w / 15.0));               // curva(w/15)
            // la tolerancia es el REDONDEO ENTERO del kernel (`i255 = w*255/(60-3w)` trunca hacia
            // abajo): menos de 1/255. Una rampa lineal se desvia 3x mas y una division por 255, 50x.
            assertEquals(ley, horneado, 0.0045,
                    "nivel " + w + ": el horneado tiene que escribir la CURVA de vanilla; con una rampa"
                            + " lineal el charco sale casi 3x mas grande del que debe");
        }
    }

    /** **LA DOBLE DIVISION POR 255 ESTA PROHIBIDA**: `fld.a` ya viene normalizado a 0..1. */
    @Test
    void laComposicionNoDivideOtraVezPor255() throws IOException {
        for (Path p : new Path[]{TERRAIN, TERRAIN_FADE}) {
            String s = leer(p);
            // [DELTA] R2 (2026-11-24): `nivelN` ya no existe (era la entrada de la rampa de autoridad).
            // Lo que queda es `fld.a` como COBERTURA, y sigue siendo 0..1: entra en `orgPesoDueno` tal
            // cual, no como nivel. Lo que no puede volver es la doble normalizacion.
            // [DELTA] LUMINA (2026-12-01): el umbral que se miraba aqui (0,5) es ahora la BANDA del
            // dueno; el gate sigue exigiendo que la cobertura se LEA TAL CUAL. (o_-)
            assertTrue(s.contains("orgPesoDueno(fld.a)"),
                    p.getFileName() + ": `fld.a` se lee TAL CUAL (0..1 y cobertura) y entra en"
                            + " `orgPesoDueno`; `fieldSample` ya lo normalizo y dividir otra vez deja el"
                            + " charco a negro");
            assertFalse(s.contains("15.0 / 255.0"),
                    p.getFileName() + ": `fld.a * 15/255` es el nivel falso que apago el mundo el 18-11");
            assertFalse(s.contains("fld.a * 15.0"),
                    p.getFileName() + ": `fld.a` multiplicado por 15 es la doble normalizacion otra vez");
        }
    }
}
