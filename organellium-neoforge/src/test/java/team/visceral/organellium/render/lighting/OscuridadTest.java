// [DELTA] D0 (2026-11-24) LA PUERTA DE LA LEY DE OSCURIDAD.
//
// QUE VIGILA: que la tabla de presets sea la del plan, que `vanilla` sea IDENTIDAD EXACTA, que el DIA
// no se toque ni con `extrema`, que `extrema` deje negro lo que ninguna fuente ilumina, que cada
// perilla sea MONOTONA y que la luz de una fuente NO se reescale. Y, por separado, que el uniform
// este en los TRES lugares (campo Java + entrada del mapa + miembro GLSL) y en los DOS shaders.
//
// POR QUE SE PUEDE PROBAR SIN CLIENTE: la forma (`luzDe`) es una funcion pura, espejo linea a linea
// del bloque de `terrain.vsh`. La foto de cueva sigue siendo la puerta del ojo, pero esta fija lo que
// NO puede pasar aunque la foto no se pueda tomar. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OscuridadTest {

    private static final Path TERRENO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");
    private static final Path ESPEJO = Path.of(
            "src/main/java/net/vulkanmod/rendergraph/radiance/pipeline/terrain/TerrainPipelineBase.java");
    private static final Path UNIFORMS = Path.of(
            "src/main/java/net/vulkanmod/vulkan/shader/Uniforms.java");

    /** 1/255: la tolerancia que pide el plan para "de dia identico". (o_-) */
    private static final double UNA_UNIDAD = 1.0 / 255.0;

    /** **LA TABLA DEL PLAN 9.3**, tal cual. Si alguien la toca, la foto de cueva tiene que volver a pasar. */
    @Test
    void losPresetsSonLaTablaDelPlan() {
        assertPreset("vanilla", 1.00, 1.00, 1.00);
        assertPreset("suave", 1.25, 0.50, 0.95);
        assertPreset("dura", 0.60, 0.15, 1.15);
        assertPreset("extrema", 0.20, 0.00, 1.30);
        // Un nombre desconocido NO puede dejar el mundo a negro: cae en vanilla (y se avisa en el log).
        assertPreset("extrma", 1.00, 1.00, 1.00);
        assertFalse(Oscuridad.presetConocido("extrma"), "una errata tiene que poder avisarse en el log");
        assertTrue(Oscuridad.presetConocido("extrema"), "el preset bueno es conocido");
    }

    private static void assertPreset(String nombre, double noche, double cuevas, double gamma) {
        float[] p = Oscuridad.preset(nombre);
        assertEquals(noche, p[0], 1e-6, nombre + ": noche");
        assertEquals(cuevas, p[1], 1e-6, nombre + ": cuevas");
        assertEquals(gamma, p[2], 1e-6, nombre + ": gamma");
    }

    /**
     * **`vanilla` ES IDENTIDAD EXACTA**, no "casi": con las tres perillas en 1 la ley devuelve la
     * misma cifra bit a bit. Es la puerta que protege lo que ya estaba bien, y en el shader se cumple
     * por construccion: con `u_OrgOscuridad = 0` el bloque NI SE EJECUTA. (o_-)
     */
    @Test
    void vanillaEsIdentidadExacta() {
        float[] v = Oscuridad.preset("vanilla");
        assertTrue(Oscuridad.esIdentidad(v[0], v[1], v[2]), "vanilla tiene que ser identidad");
        for (int c = 0; c <= 20; c++) {
            for (int b = 0; b <= 20; b++) {
                for (int s = 0; s <= 4; s++) {
                    double cielo = c / 20.0;
                    double bloque = b / 20.0;
                    double sol = s / 4.0;
                    assertEquals(cielo + bloque,
                            Oscuridad.luzDe(v[0], v[1], v[2], cielo, bloque, sol), 1e-12,
                            "vanilla tiene que devolver cielo+bloque exacto (cielo " + cielo
                                    + " bloque " + bloque + ")");
                }
            }
        }
    }

    /**
     * **EL DIA NO SE TOCA, EN NINGUN PRESET.** Con el sol arriba (`sol = 1`) y sin emisores, la luz de
     * cielo de un pixel de dia (que en el lightmap esta SATURADA, ~1) sale identica dentro de 1/255.
     * Lo que queda por debajo de ~0,95 es penumbra y ahi la perilla SI trabaja: para eso esta. (o_-)
     */
    @Test
    void elDiaNoSeTocaEnNingunPreset() {
        double peor = 0.0;
        for (String nombre : new String[] {"suave", "dura", "extrema"}) {
            float[] p = Oscuridad.preset(nombre);
            for (double cielo : new double[] {0.95, 1.00, 1.10, 1.30}) {
                double out = Oscuridad.luzDe(p[0], p[1], p[2], cielo, 0.0, 1.0);
                double d = Math.abs(out - cielo);
                peor = Math.max(peor, d);
                assertTrue(d <= UNA_UNIDAD, String.format(Locale.ROOT,
                        "%s: de dia (cielo %.2f) la ley devuelve %.4f, se mueve %.1f/255 (>1/255)",
                        nombre, cielo, out, d * 255.0));
            }
        }
        System.out.printf(Locale.ROOT, "[oscuridad] peor desvio de dia: %.2f/255%n", peor * 255.0);
    }

    /**
     * **EL DIA NO SE TOCA NI CON UNA ANTORCHA AL LADO.** Este es el caso que la primera version de D0
     * fallaba: `cuevas` solo miraba la luz de BLOQUE, asi que con `extrema` (cuevas = 0) el ANILLO de un
     * charco a mediodia (luz de bloque < 0,35, donde `fuente` no llega a 1) se apagaba casi del todo
     * (a bloque 0,1 su factor era 0,198 => -80 %), y `gamma` curvaba los medios tonos del cielo (0,6 ->
     * 0,546 = 13,8/255). Las dos cosas violan "de dia identico" y solo se ven si la puerta mira un pixel
     * de dia CON fuente o con el cielo compuesto por debajo de 1 (AO y tinte del vertice). Con la
     * compuerta `dia = max(fuente, sol)` los tres factores valen 1,0 con `sol = 1` y la ley devuelve
     * `cielo + bloque` EXACTO: es la puerta "de dia identico" del plan 9.4. (o_-)
     */
    @Test
    void elDiaNoSeTocaConEmisoresAlLado() {
        for (String nombre : new String[] {"suave", "dura", "extrema", "vanilla"}) {
            float[] p = Oscuridad.preset(nombre);
            // 0,6 es el caso de `gamma`: el detector de sol es `skyTerm` CRUDO, asi que con el sol
            // arriba el cielo COMPUESTO (que lleva AO y tinte) puede valer 0,6 y gamma no puede tocarlo.
            for (double cielo : new double[] {0.6, 0.9, 1.0, 1.3}) {
                for (double bloque : new double[] {0.0, 0.2, 0.5, 1.0, 1.4}) {
                    double out = Oscuridad.luzDe(p[0], p[1], p[2], cielo, bloque, 1.0);
                    assertEquals(cielo + bloque, out, 1e-12, String.format(Locale.ROOT,
                            "%s: de dia (cielo %.2f, fuente %.2f) la ley devuelve %.6f en vez de %.6f:"
                                    + " cuevas o gamma se estan comiendo el dia",
                            nombre, cielo, bloque, out, cielo + bloque));
                }
            }
        }
    }

    /**
     * **EL BLOQUE DE OSCURIDAD ES EL MISMO EN LOS DOS SHADERS.** Se copia en `terrain.vsh` y en
     * `terrain_fade.vsh` (mitad cercana y mitad con niebla): si uno se arregla y el otro no, media
     * pantalla cumple y la otra media miente, que es el peor sitio donde puede vivir un defecto.
     * Ademas fija la FORMA del arreglo del dia (`dia = max(fuente, sol)`) en los dos. (o_-)
     */
    @Test
    void elBloqueDeOscuridadEsElMismoEnLosDosShaders() throws Exception {
        String a = bloqueOscuridad(leer(TERRENO));
        String b = bloqueOscuridad(leer(FADE));
        assertEquals(a, b, "el bloque de oscuridad tiene que ser identico en los dos shaders del terreno");
        assertTrue(a.contains("float dia = max(fuente, sol);"),
                "falta la compuerta del dia: `cuevas` y `gamma` volverian a comerse el mediodia");
        assertTrue(a.contains("mix(u_OrgCuevas, 1.0, dia)"), "cuevas tiene que usar la compuerta del dia");
        assertTrue(a.contains("max(smoothstep(0.35, 1.0, lum), sol)"),
                "gamma tiene que mezclarse con la identidad tambien por el sol");
    }

    /** El texto del `if (u_OrgOscuridad > 0.5) { ... }`, con los saltos normalizados. (o_-) */
    private static String bloqueOscuridad(String shader) {
        String marca = "if (u_OrgOscuridad > 0.5) {";
        int i = shader.indexOf(marca);
        assertTrue(i >= 0, "no encuentro el bloque de oscuridad en el shader");
        String cierre = "\n        }";
        int j = shader.indexOf(cierre, i);
        assertTrue(j > i, "no encuentro el cierre del bloque de oscuridad");
        return shader.substring(i, j + cierre.length()).replace("\r\n", "\n");
    }

    /** **`extrema` DEJA NEGRO LO QUE NINGUNA FUENTE ILUMINA** (gate del plan 9.4). (o_-) */
    @Test
    void extremaDejaNegroLaCuevaSinFuentes() {
        float[] p = Oscuridad.preset("extrema");
        double out = Oscuridad.luzDe(p[0], p[1], p[2], 0.0, 0.0, 0.0);
        System.out.printf(Locale.ROOT, "[oscuridad] extrema, cueva sin fuentes: %.6f%n", out);
        assertEquals(0.0, out, 1e-12, "sin cielo y sin fuente, extrema tiene que dar 0 exacto");
    }

    /**
     * **LA LUZ DE UNA FUENTE NO SE REESCALA.** El centro de un charco esta saturado (>= 1): la
     * oscuridad no puede bajarlo, o `planicie_check` (los pozos a 186 de luma) se cae. El exponente se
     * mezcla con la identidad justo ahi. (o_-)
     */
    @Test
    void laLuzDeUnaFuenteNoSeReescala() {
        for (String nombre : new String[] {"suave", "dura", "extrema"}) {
            float[] p = Oscuridad.preset(nombre);
            for (double bloque : new double[] {1.0, 1.1, 1.25}) {
                double out = Oscuridad.luzDe(p[0], p[1], p[2], 0.0, bloque, 0.0);
                assertEquals(bloque, out, 1e-9, String.format(Locale.ROOT,
                        "%s: el pozo (%.2f) se movio a %.4f: la oscuridad no reescala las fuentes",
                        nombre, bloque, out));
            }
        }
    }

    /**
     * **MONOTONIA EN CADA PERILLA.** Bajar `noche` o `cuevas` nunca puede aclarar; subir `gamma` nunca
     * puede aclarar. Sin esto, un preset podria encender una zona que otro apaga y el A/B de la foto
     * dejaria de significar algo. (o_-)
     */
    @Test
    void lasTresPerillasSonMonotonas() {
        double[] noches = {0.0, 0.2, 0.6, 1.0, 1.25, 1.5};
        double[] cuevas = {0.0, 0.15, 0.5, 0.85, 1.0};
        double[] gammas = {0.7, 0.95, 1.0, 1.15, 1.3, 1.6};
        for (double cielo : new double[] {0.0, 0.2, 0.4, 0.7}) {
            for (double bloque : new double[] {0.0, 0.1, 0.3, 0.6, 1.0}) {
                for (double sol : new double[] {0.0, 0.5, 1.0}) {
                    // noche: mas grande = mas suave => nunca menos luz.
                    double ant = -1.0;
                    for (double n : noches) {
                        double v = Oscuridad.luzDe((float) n, 1.0f, 1.0f, cielo, bloque, sol);
                        assertTrue(v >= ant - 1e-12, "noche " + n + " aclara menos que la anterior");
                        ant = v;
                    }
                    // cuevas: idem.
                    ant = -1.0;
                    for (double c : cuevas) {
                        double v = Oscuridad.luzDe(0.6f, (float) c, 1.0f, cielo, bloque, sol);
                        assertTrue(v >= ant - 1e-12, "cuevas " + c + " aclara menos que la anterior");
                        ant = v;
                    }
                    // gamma: mas grande = mas oscuro (nunca mas luz).
                    ant = Double.MAX_VALUE;
                    for (double g : gammas) {
                        double v = Oscuridad.luzDe(0.6f, 0.15f, (float) g, cielo, bloque, sol);
                        assertTrue(v <= ant + 1e-12, "gamma " + g + " aclara mas que la anterior");
                        ant = v;
                    }
                }
            }
        }
    }

    /**
     * **EL UNIFORM ESTA EN LOS TRES LUGARES, Y EN LOS DOS SHADERS.** Un miembro que falta en el espejo
     * Java o en `terrain_fade.vsh` deja la mitad de la pantalla sin la perilla (o peor: desalinea el
     * UBO entero y el MVP sale mal). Es la landmine 175 en su version de uniform. (x_x)
     */
    @Test
    void losTresLugaresDelUniformEstanAlFinal() throws Exception {
        String[] campos = {"float u_OrgNoche;", "float u_OrgCuevas;", "float u_OrgGamma;",
                "float u_OrgOscuridad;"};
        for (Path p : new Path[] {TERRENO, FADE}) {
            String s = leer(p);
            for (String c : campos) {
                assertTrue(s.contains(c), p.getFileName() + ": falta el miembro GLSL `" + c + "`");
            }
            // Y van DESPUES del ultimo vec4 del bloque (std140: los float apilan al final). (o_-)
            assertTrue(s.indexOf("vec4 u_OrgFieldSec;") < s.indexOf("float u_OrgNoche;"),
                    p.getFileName() + ": las perillas van AL FINAL del bloque, tras `u_OrgFieldSec`");
        }
        String espejo = leer(ESPEJO);
        int anterior = espejo.indexOf("Vector4f u_OrgFieldSec;");
        assertTrue(anterior > 0, "el espejo Java perdio `u_OrgFieldSec`");
        for (String c : new String[] {"float u_OrgNoche;", "float u_OrgCuevas;",
                "float u_OrgGamma;", "float u_OrgOscuridad;"}) {
            int i = espejo.indexOf(c);
            assertTrue(i > anterior, "el espejo Java tiene que declarar `" + c + "` despues del ultimo vec4");
            anterior = i;
        }
        // Y las CUATRO entradas del mapa, o el valor no llega (queda en 0 => apagado SIEMPRE). (o_-)
        String uniforms = leer(UNIFORMS);
        for (String clave : new String[] {"u_OrgNoche", "u_OrgCuevas", "u_OrgGamma", "u_OrgOscuridad"}) {
            assertTrue(uniforms.contains("\"" + clave + "\""),
                    "falta la entrada `" + clave + "` en `Uniforms.vec1f_uniformMap`");
        }
    }

    /**
     * **[DELTA] R3b (2026-11-24): LA MISMA LEY EN LAS ENTIDADES QUE EN EL TERRENO.**
     *
     * <p>Los 11 shaders de entidad que componen luz (6 con `lightMapColor = ...` y 5 con el ayudante
     * `orgLuzEntidad(...)`) llevan ahora el bloque de oscuridad de D0, y lo llevan COPIADO. Copiar una
     * ley en 13 ficheros es exactamente como un defecto se queda en la mitad de la pantalla: si uno se
     * arregla y los otros no, un mob junto a una antorcha y el suelo que pisa se apagan distinto, y hoy
     * ninguna foto lo veria (la escena `mob` mide UNA entidad).</p>
     *
     * <p>La puerta extrae las SIETE lineas de la ley de cada fichero, quita la indentacion y normaliza
     * SOLO los nombres de los operandos (el terreno usa `skyTerm`/`cielo`/`aporte`/`tOsc`; la forma
     * explicita `orgSky`/`orgAporte`/`orgOsc`; el ayudante `sky`/`bloque`/`osc`). Aritmetica igual,
     * nombres distintos: si alguien toca la ley en un solo sitio, aqui sale.</p>
     */
    @Test
    void elBloqueDeOscuridadEsElMismoEnLasEntidadesQueEnElTerreno() throws Exception {
        String canonica = leyNormalizada(leer(TERRENO), true);
        assertEquals(canonica, leyNormalizada(leer(FADE), true), "terrain_fade.vsh se separo de terrain.vsh");
        assertTrue(canonica.contains("float dia = max(fuente, sol);"),
                "falta la compuerta del dia en la ley canonica");
        int n = 0;
        for (String c : ENTIDADES) {
            String src = leer(entidad(c));
            assertEquals(1, contar(src, "u_OrgOscuridad > 0.5"),
                    c + ": el bloque de oscuridad tiene que estar UNA vez");
            assertEquals(1, contar(src, "float u_OrgOscuridad;"),
                    c + ": el miembro del UBO tiene que estar UNA vez");
            assertEquals(canonica, leyNormalizada(src, false),
                    c + ": la ley de oscuridad no es la del terreno (un mob y el suelo que pisa se"
                            + " apagarian distinto)");
            n++;
        }
        assertEquals(11, n, "son 11 los shaders de entidad que componen luz");
        System.out.printf(Locale.ROOT,
                "[oscuridad] la MISMA ley en %d shaders de entidad y en los 2 del terreno%n", n);
    }

    /** Los 11 shaders de entidad con composicion de luz, por carpeta. (o_-) */
    private static final String[] ENTIDADES = {"rendertype_entity_cutout", "rendertype_entity_cutout_no_cull",
            "rendertype_entity_cutout_no_cull_z_offset", "rendertype_entity_smooth_cutout",
            "rendertype_entity_solid", "rendertype_entity_translucent", "rendertype_entity_no_outline",
            "rendertype_entity_translucent_cull", "rendertype_armor_cutout_no_cull",
            "rendertype_entity_decal", "rendertype_item_entity_translucent_cull"};

    /**
     * **[DELTA] R3-particulas (2026-11-30): LA PARTICULA OBEDECE LA MISMA LEY QUE EL RESTO.**
     *
     * <p>El ultimo cabo de R3. Hasta hoy `particle.vsh` leia SOLO el lightmap de vanilla, asi que una
     * particula en una cueva con `extrema` seguia brillando mientras el suelo y los mobs ya se apagaban.
     * Ahora lleva el MISMO bloque de siete lineas que el terreno y las entidades, con las cuatro perillas
     * en su UBO del vertice.</p>
     *
     * <p>Se vigilan las dos cosas que pueden faltar sin dar error: el bloque de la ley (una vez) y el
     * miembro del UBO (una vez). El tercer cabo, la composicion (la banda del dueno, `orgPropio`, plena luz),
     * lo vigila `LeyTest.laParticulaEntregaUnaSolaLeyConElCorteDelTerreno`.</p>
     */
    @Test
    void laParticulaObedeceLaLeyDelTerreno() throws Exception {
        String canonica = leyNormalizada(leer(TERRENO), true);
        String src = leer(entidad("particle"));
        assertEquals(1, contar(src, "u_OrgOscuridad > 0.5"),
                "particle.vsh: el bloque de oscuridad tiene que estar UNA vez");
        assertEquals(1, contar(src, "float u_OrgOscuridad;"),
                "particle.vsh: el miembro del UBO tiene que estar UNA vez");
        assertEquals(canonica, leyNormalizada(src, false),
                "particle.vsh: la ley de oscuridad no es la del terreno (una particula en una cueva se"
                        + " apagaria distinto que el suelo que la rodea)");
        assertTrue(src.contains("orgPesoDueno(fld.a)"),
                "particle.vsh: falta la BANDA del dueno del campo a vanilla (la MISMA que R2/R3a)");
        System.out.println("[oscuridad] la PARTICULA entrega la misma ley que el terreno y las entidades");
    }

    private static Path entidad(String carpeta) {
        return Path.of("src/main/resources/assets/vulkanmod/shaders/minecraft/core/" + carpeta + "/"
                + carpeta + ".vsh");
    }

    /**
     * Las SIETE lineas de la ley (`float sol = ...` hasta el cierre de `lumOsc`), sin indentacion y con
     * los operandos normalizados. Es la forma que comparten terreno y entidades. (o_-)
     */
    private static String leyNormalizada(String shader, boolean terreno) {
        StringBuilder sb = new StringBuilder();
        boolean dentro = false;
        for (String l : shader.replace("\r\n", "\n").split("\n")) {
            if (!dentro && l.contains("float sol = smoothstep(0.55, 0.95, dot(")) {
                dentro = true;
            }
            if (!dentro) {
                continue;
            }
            sb.append(l.trim()).append('\n');
            if (l.contains("max(smoothstep(0.35, 1.0, lum), sol));")) {
                break;
            }
        }
        String ley = sb.toString();
        assertTrue(ley.length() > 0, "no encuentro la ley de oscuridad en el shader");
        if (terreno) {
            return ley.replace("skyTerm", "S").replace("cielo", "S")
                    .replace("tOsc", "O").replace("aporte", "A");
        }
        // [DELTA] R3-particulas (2026-11-30): `aporte` es el nombre del termino de bloque en la
        // PARTICULA (`orgAporte` en la forma explicita de entidad ya se sustituye antes; el ayudante usa
        // `bloque`). Se normaliza junto a los demas: es el mismo termino con otro nombre. (o_-)
        return ley.replace("orgSky", "S").replace("orgAporte", "A").replace("orgOsc", "O")
                .replace("sky", "S").replace("bloque", "A").replace("aporte", "A").replace("osc", "O");
    }

    /** Cuantas veces aparece `aguja` en `texto` (sin solaparse). (o_-) */
    private static int contar(String texto, String aguja) {
        int n = 0;
        int i = 0;
        while ((i = texto.indexOf(aguja, i)) >= 0) {
            n++;
            i += aguja.length();
        }
        return n;
    }

    private static String leer(Path p) throws Exception {
        return Files.readString(p);
    }

    /** Las claves de configuracion son las del plan (con el prefijo del mod). (o_-) */
    @Test
    void lasClavesSonLasDelPlan() {
        assertEquals("organellium.lumina.oscuridad", Oscuridad.KEY_PRESET);
        assertEquals("organellium.lumina.oscuridad.noche", Oscuridad.KEY_NOCHE);
        assertEquals("organellium.lumina.oscuridad.cuevas", Oscuridad.KEY_CUEVAS);
        assertEquals("organellium.lumina.gamma", Oscuridad.KEY_GAMMA);
    }

    /** Una clave con basura NO puede tumbar la resolucion: se hereda el valor global. (o_-) */
    @Test
    void unValorIlegibleHeredaElGlobal() {
        Map<String, String> claves = new HashMap<>();
        claves.put(Oscuridad.KEY_NOCHE + ".minecraft:overworld", "no-es-un-numero");
        float[] p = Oscuridad.resolver("minecraft:overworld", claves, new float[] {0.6f, 0.15f, 1.15f});
        assertEquals(0.6f, p[0], 1e-6, "un texto ilegible tiene que heredar, no dar 0");
    }
}
