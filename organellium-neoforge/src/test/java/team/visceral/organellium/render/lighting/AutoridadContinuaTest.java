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
 * **EL CAMPO CEDE DONDE NO APORTA, Y CEDE SUAVE.**
 *
 * <p>EL REPORTE: <i>"cuando hay varias luces en un lugar se bugea terriblemente, salen muchos parches
 * y no se ilumina correctamente"</i>. La autoridad del campo era el alfa del atlas: 0 o 255. Eso da
 * dos sintomas con una sola causa:</p>
 *
 * <ul>
 *   <li>la frontera campo/vanilla es una SUPERFICIE DURA de un bloque => en terreno escalonado, y con
 *       varias luces, se ve como islas y escaleras (el parche);</li>
 *   <li>el alfa se marca ANTES de la oclusion (a proposito: asi el muro tapa), asi que un emisor
 *       tapado deja autoridad 1 con luz 0 => el `mix` borra la luz de vanilla y queda un parche
 *       NEGRO con el borde del RADIO del emisor, no el del muro.</li>
 * </ul>
 *
 * <p>LA LEY (F16): la autoridad es {@code caja * rampa}, donde {@code caja} es el alfa binario (el
 * candado del far tier, que NO se toca) y {@code rampa = smoothstep(0, 0.30, luma(nuestro campo))}.
 * La rampa es continua porque la luz lo es: cae a 0 en la sombra, en el ultimo escalon del alcance y
 * fuera de la caja. Donde vale 0 manda el termino de vanilla YA TENIDO con el color de la fuente, que
 * es lo que evita el halo blanco en el borde. (⌒‿⌒)</p>
 */
class AutoridadContinuaTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");
    private static final Path TERRENO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");

    /** El umbral declarado en el include: 0,30. */
    private static final double UMBRAL = 0.30;

    /** La rampa tal cual el shader (`smoothstep(0, U, luma)`). (o_-) */
    private static double rampa(double luma) {
        double t = Math.max(0.0, Math.min(1.0, (luma - 0.0) / (UMBRAL - 0.0)));
        return t * t * (3.0 - 2.0 * t);
    }

    /** La luz de una muestra del SUELO de una antorcha (nivel 14) a `dx` bloques, en 0..1. */
    private static double luzDelSuelo(int dx) {
        return PaseLuz.brilloDeUnaFuente(PaseLuz.alcanceDe(14),
                PaseLuz.distanciaDelCharco(dx, -1, 0));
    }

    /**
     * **LOS DOS SINTOMAS, CON NUMEROS.** La autoridad en el centro, en el borde y en la sombra. Si el
     * centro no llega a 1 el charco se apaga; si la sombra no vale 0 el campo pinta negro encima de
     * vanilla; si el borde vale 1 la frontera sigue siendo dura.
     */
    @Test
    void laAutoridadCaeEnLaSombraYEnElBordeYNoEnElCentro() {
        double centro = rampa(luzDelSuelo(1));
        double medio = rampa(luzDelSuelo(8));
        double borde = rampa(luzDelSuelo(13));
        double sombra = rampa(0.0);
        System.out.printf(Locale.ROOT, "[autoridad] centro=%.3f  a 8 bloques=%.3f  a 13=%.3f  sombra=%.3f%n",
                centro, medio, borde, sombra);

        assertEquals(1.0, centro, 1e-9, "en el centro el campo es la autoridad SIN recortes");
        assertEquals(0.0, sombra, 1e-9, "sin luz propia la autoridad es 0: manda vanilla, no se pinta negro");
        assertTrue(borde < 0.10, "en el ultimo escalon del alcance el campo ya casi no manda (" + borde + ")");
        assertTrue(medio > 0.2 && medio < 0.8, "la transicion tiene que ser una RAMPA, no un salto (" + medio + ")");

        // Y monotona: no puede haber un anillo con mas autoridad que el interior (el defecto de la
        // noche 6, "despues de la sombra hay un ligero tono de la propia luz").
        double anterior = 2.0;
        for (int d = 0; d <= 14; d++) {
            double a = rampa(luzDelSuelo(d));
            assertTrue(a <= anterior + 1e-12,
                    "la autoridad sube hacia el borde en d=" + d + " (" + a + " > " + anterior + ")");
            anterior = a;
        }
    }

    /**
     * **LA COLA NO ENTRA EN LA BANDA DE TRANSICION.** Se suma con `1 - caja` (el alfa binario), NO con
     * `1 - cobertura`. Si entrara con la rampa, su color se sumaria en los 4-5 bloques donde el campo
     * cede y volveria el velo calido detras de la sombra. Es una puerta de TEXTO porque el defecto es
     * exactamente una linea.
     */
    @Test
    void laColaUsaLaCajaBinariaYNoLaRampa() {
        for (Path p : new Path[]{TERRENO, FADE}) {
            String src = leer(p);
            assertTrue(src.contains("orgRampaAutoridad(fld.rgb)"),
                    p.getFileName() + ": la autoridad tiene que pasar por la rampa");
            assertTrue(src.contains("cola * (1.0 - caja)"),
                    p.getFileName() + ": la cola se suma con el alfa binario, no con la cobertura");
            assertFalse(src.contains("cola * (1.0 - cobertura)"),
                    p.getFileName() + ": la cola NO puede usar la rampa (reabre el anillo de la noche 6)");
            assertFalse(src.contains("vec3 cobertura = vec3(clamp(fld.a, 0.0, 1.0));"),
                    p.getFileName() + ": la cobertura no puede volver a ser el alfa a secas");
        }
        String inc = leer(INCLUDE);
        assertTrue(inc.contains("ORG_AUTORIDAD_UMBRAL = 0.30"),
                "el umbral vive en el include, en un solo sitio");
        assertTrue(inc.contains("float orgRampaAutoridad(vec3 fldRgb)"),
                "y la rampa es UNA funcion, no una formula copiada en cada shader");
    }

    /**
     * **EL MIX NO PUEDE SUMAR.** Con `c` en 0..1 el resultado esta entre los dos extremos: no hay
     * ninguna combinacion que de mas luz que la fuente. Es la garantia de que suavizar la autoridad no
     * resucita el anillo brillante ni el "charco mas claro que su propia antorcha".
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
                    double techo = Math.max(van, pro);
                    peor = Math.max(peor, m - techo);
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
