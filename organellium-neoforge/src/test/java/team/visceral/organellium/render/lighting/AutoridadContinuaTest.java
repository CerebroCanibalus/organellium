// [DELTA] R2 (2026-11-24) LA PUERTA DE LA PROPIEDAD DE LA LUZ DE BLOQUE.
//
// OJO AL NOMBRE: esta clase se llamaba asi porque probaba una RAMPA CONTINUA de autoridad
// (`smoothstep(0, 0.10, nivelN)`). Esa rampa se borro con R2 (`docs/plans/luz-estado-unico.md` 8) y lo
// que se prueba ahora es su sustituta: la luz de bloque tiene DUENO por muestra. El nombre del fichero
// se conserva porque media docena de documentos lo citan por el, y renombrarlo dejaria esas citas
// mentirosas sin avisar. (x_x)
//
// [DELTA] LUMINA (2026-12-01) **Y EL TRASPASO ES UNA BANDA, NO UN CORTE SECO.** El corte binario de R2
// estaba en `fld.a >= 0.5`, o sea en NIVEL 7,5: ahi nuestra ley y la de vanilla no valen lo mismo, y
// MEDIDO en la foto `planicie` `lagK-plan8-fabrica` el pozo caia 78 -> 42 de luma **en UN bloque**
// (nivel 7 nuestro, nivel 6 de vanilla). Reporte del General: "practicamente puedes contar los bloques
// sobre los que iluminan". Ahora el ultimo tramo del alcance (3 bloques, nivel 3) entrega la mezcla
// CONVEXA de las dos leyes: nunca la suma, nunca mas luz que la mayor de las dos.
//
// POR QUE ES UN GATE: la composicion vieja hacia `compuesto = suyo*(1-autoridad) + propio`; con la
// autoridad cerca de 0 eso SUMA nuestra luz ENCIMA de la de vanilla, y el `fade` del borde volvia a
// mezclar las mismas dos cosas. Es el "la luz se ve sobrepuesta" del reporte y la razon de fondo de una
// clase entera de defectos (landmines 142/193/194/199/200): dos leyes que hay que hacer coincidir en
// cada borde, en las mismas unidades y con el mismo acabado. (o_-)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutoridadContinuaTest {

    private static final Path INCLUDE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");
    private static final Path INCLUDE_LEY = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_ley.glsl");
    private static final Path TERRENO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");
    private static final Path TERRENO_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh");
    private static final Path FADE_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.fsh");

    /**
     * La BANDA del dueno, tal cual el shader: `ORG_DUENO_BANDA` = 0,20, o sea **nivel 3**. Por encima
     * manda LUMINA entera; con cobertura 0 manda vanilla entera; en medio, mezcla CONVEXA. (o_-)
     */
    private static final double BANDA = 0.20;

    /** `smoothstep(0, BANDA, cobertura)`: el peso de NUESTRA ley. Espejo de `orgPesoDueno`. (o_-) */
    private static double peso(double cobertura) {
        double t = Math.max(0.0, Math.min(1.0, cobertura / BANDA));
        return t * t * (3.0 - 2.0 * t);
    }

    /**
     * La luz de bloque ENTREGADA: la mezcla CONVEXA de las dos leyes. Convexa es el contrato: el
     * resultado esta SIEMPRE entre las dos y nunca por encima de la mayor, que es lo que separa esto de
     * la suma que R2 quito. (o_-)
     */
    private static double entregado(double nuestra, double vanilla, double cobertura) {
        double w = peso(cobertura);
        return vanilla * (1.0 - w) + nuestra * w;
    }

    /**
     * **EL DEFECTO, EN UNA LINEA.** Donde mandamos nosotros y no llega luz, el pixel es NEGRO aunque
     * vanilla pintaria un charco: es lo que hace visible la sombra que el march de oclusion ya calcula.
     * Con la composicion vieja (`compuesto = suyo*(1-autoridad) + propio`) vanilla seguia sumando ahi y
     * la sombra se borraba. (x_x)
     */
    @Test
    void dondeMandamosNosotrosNoEntraNadaDeVanilla() {
        assertEquals(0.0, entregado(0.0, 0.9, 1.0), 1e-12,
                "un muro tapado (nuestra luz 0) tiene que quedar NEGRO aunque vanilla ilumine 0,9");
        assertEquals(0.0, entregado(0.0, 0.9, BANDA), 1e-12,
                "y en el borde de la banda (nivel 3) tambien: la banda solo reparte el ULTIMO tramo, no"
                        + " devuelve el medio tono a vanilla");
        assertEquals(0.35, entregado(0.35, 0.9, 1.0), 1e-12,
                "donde mandamos se entrega NUESTRA cifra, no una mezcla con la de vanilla");
        System.out.printf(Locale.ROOT, "[dueno] sombra nuestra=0,0 vanilla=0,9 -> %.3f%n",
                entregado(0.0, 0.9, 1.0));
    }

    /** **SIN DATO, VANILLA ENTERA Y A LA VISTA**: no se le quita ni se le suma nada. (o_-) */
    @Test
    void sinDatoSeEntregaVanillaTalCual() {
        assertEquals(0.9, entregado(0.0, 0.9, 0.0), 1e-12,
                "sin emisor que alcance, el pixel tiene que ser EXACTAMENTE vanilla");
        assertEquals(0.9, entregado(0.8, 0.9, 0.0), 1e-12,
                "y con cobertura 0 el peso es CERO exacto: ni un 1 % de nuestra ley se cuela fuera del"
                        + " alcance (seria un agujero negro en el borde de la caja)");
    }

    /**
     * **NUNCA MAS LUZ QUE LA MAYOR DE LAS DOS.** Se recorre la rejilla de las dos leyes y todas las
     * coberturas, y se exige que el resultado este ENTRE ellas: convexo. Es la forma de decir "no hay
     * dos luces a la vez" sin depender de ningun acabado ni de ningun umbral. (o_-)
     */
    @Test
    void laComposicionNuncaSumaYEsConvexa() {
        double peorExceso = 0.0;
        for (int v = 0; v <= 40; v++) {
            for (int p = 0; p <= 40; p++) {
                double van = v / 40.0;
                double pro = p / 40.0;
                for (int c = 0; c <= 20; c++) {
                    double cobertura = c / 20.0;
                    double e = entregado(pro, van, cobertura);
                    assertTrue(e >= Math.min(van, pro) - 1e-12,
                            "cobertura " + cobertura + ": se entrego " + e + ", menos que la ley mas"
                                    + " debil de las dos (eso deja agujeros)");
                    assertTrue(e <= Math.max(van, pro) + 1e-12,
                            "cobertura " + cobertura + ": se entrego " + e + ", mas que la ley mas"
                                    + " fuerte de las dos (eso es la SUMA que R2 quito)");
                    peorExceso = Math.max(peorExceso, e - Math.max(van, pro));
                }
            }
        }
        System.out.printf(Locale.ROOT, "[dueno] exceso maximo sobre la mayor de las dos leyes: %.3e%n",
                peorExceso);
        assertTrue(peorExceso <= 1e-12, "la composicion no puede dar mas luz que la mayor de las dos leyes");
    }

    /**
     * **EL PESO ES MONOTONO Y CRUZA LA BANDA UNA SOLA VEZ.** Un peso que oscile con la cobertura dibuja
     * ANILLOS alrededor del emisor (el anillo es el defecto del 2026-11-30): subir la cobertura no puede
     * bajar nuestra parte nunca. (o_-)
     */
    @Test
    void elPesoEsMonotonoYCruzaLaBandaUnaSolaVez() {
        double anterior = -1.0;
        for (int c = 0; c <= 200; c++) {
            double cobertura = c / 200.0;
            double w = peso(cobertura);
            assertTrue(w >= anterior - 1e-12,
                    "el peso BAJO al subir la cobertura (" + cobertura + "): eso es un anillo");
            anterior = w;
        }
        assertEquals(0.0, peso(0.0), 1e-12, "sin cobertura, cero nuestro");
        assertEquals(1.0, peso(BANDA), 1e-12, "en el techo de la banda, todo nuestro");
        assertEquals(1.0, peso(1.0), 1e-12, "y por encima, todo nuestro");
    }

    /**
     * **LA BANDA VIVE EN EL ULTIMO TRAMO DEL ALCANCE, NUNCA EN LOS MEDIOS TONOS.**
     *
     * <p>[DELTA] LUMINA (2026-12-01) El corte de R2 estaba en `fld.a >= 0.5` = nivel 7,5, y ahi las dos
     * leyes se separan: MEDIDO en la foto `planicie` `lagK-plan8-fabrica`, el pozo caia 78 de luma en
     * r=7 (nuestro) y 42 en r=8 (vanilla): 35 de luma en UN bloque, que es "puedes contar los bloques".
     * La banda tiene que acabar en nivel 3 o menos, donde las dos leyes ya son pequeñas y el reparto no
     * se ve. Si alguien la sube otra vez al medio tono, este test lo dice con el numero delante.</p>
     */
    @Test
    void laBandaViveEnElUltimoTramoDelAlcance() throws Exception {
        String inc = Files.readString(INCLUDE_LEY);
        assertTrue(inc.contains("#define ORG_DUENO_BANDA 0.20"),
                "organellium_ley.glsl: falta (o cambio) `ORG_DUENO_BANDA 0.20`; si el cambio es"
                        + " deliberado, mueve tambien el numero de este gate");
        assertEquals(3.0, BANDA * 15.0, 1e-9,
                "la banda tiene que acabar en el NIVEL 3 (tres bloques del alcance del emisor)");
        assertTrue(BANDA < 0.5 - 1e-9,
                "0,5 es nivel 7,5: ahi las dos leyes se separan 35 de luma en un bloque (medido)");
        assertTrue(inc.contains("float orgPesoDueno(float cobertura)"),
                "organellium_ley.glsl: falta `orgPesoDueno`, el unico sitio donde vive la banda");
    }

    /**
     * **LA SOMBRA SIGUE SIENDO NUESTRA.** El muro NO baja la cobertura: el horneado marca el nivel (el
     * alfa) ANTES del march de oclusion, asi que detras de un muro la cobertura sigue siendo 1 y lo que
     * se entrega es nuestro campo (0). Si alguien invierte ese orden, la propiedad se cae justo donde
     * mas importa y la luz de vanilla vuelve a pintar detras de la sombra. (x_x)
     */
    @Test
    void elMuroNoCedeLaPropiedadPorqueElNivelSeMarcaAntesDeLaOclusion() throws Exception {
        String kernel = Files.readString(Path.of(
                "src/main/resources/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh"));
        int cobertura = kernel.indexOf("maxNivel = max(maxNivel, w);");
        int oclusion = kernel.indexOf("orgTransmitencia255(ep, blk");
        assertTrue(cobertura > 0 && oclusion > 0, "las dos piezas tienen que estar en el kernel");
        assertTrue(cobertura < oclusion,
                "el NIVEL (el alfa) se marca ANTES de la transmitancia: si fuera despues, un muro"
                        + " dejaria la muestra sin cobertura y la luz de vanilla volveria a pintar"
                        + " detras de la sombra");
    }

    /**
     * **EL TRASPASO ES UNA BANDA EN LOS DOS SHADERS DE TERRENO, Y LAS DOS RAMAS SON LAS MISMAS.**
     *
     * <p>Son dos ficheros (el normal y el del borde/LOD) y un cambio que llega a uno solo miente en la
     * mitad de la pantalla. Y el traspaso tiene que salir de la MISMA funcion (`orgPesoDueno`), no de un
     * numero repetido en cada shader: es lo que hacia que el corte de R2 se pudiera mover en uno y no en
     * el otro. (o_-)</p>
     */
    @Test
    void elTraspasoEsUnaBandaEnLosDosShadersDeTerreno() throws Exception {
        for (Path p : new Path[]{TERRENO, FADE}) {
            String src = leer(p);
            String nombre = p.getFileName().toString();
            assertTrue(src.contains("orgPesoDueno(fld.a)"),
                    nombre + ": falta la BANDA del dueno (`orgPesoDueno(fld.a)`); el corte seco en 0,5"
                            + " se fue el 2026-12-01 (35 de luma en un bloque, medido)");
            assertTrue(src.contains("vec3 suyo = Color.rgb * blockTerm;"),
                    nombre + ": la ley de VANILLA tiene que estar calculada: es un extremo de la mezcla"
                            + " y lleva el color del vertice UNA vez");
            assertTrue(src.contains(
                            "aporte = mix(suyo, propio * mix(vec3(1.0), Color.rgb, 0.5), orgPesoDueno(fld.a));"),
                    nombre + ": el traspaso es `mix(vanilla, nuestro, peso)`: CONVEXO y con el tinte del"
                            + " bloque a media fuerza en el termino propio");
            assertTrue(src.contains("vec3 total = cielo + aporte;"),
                    nombre + ": el total es CIELO (de vanilla) + UNA luz de bloque, no dos");
            assertTrue(src.contains("vec3 cielo = Color.rgb * skyTerm;"),
                    nombre + ": el cielo sigue siendo de vanilla (hora, luna, tormenta, gamma)");
            // Los COMENTARIOS citan el codigo viejo a proposito (explican que se quito y por que): se
            // mira solo el codigo. (o_-)
            String codigo = src.replaceAll("(?m)//.*$", "");
            for (String muerto : new String[]{"autoridad", "compuesto", "orgFieldFade(preWavePos)"}) {
                assertFalse(codigo.contains(muerto),
                        nombre + ": `" + muerto + "` era la composicion vieja (rampa + segunda mezcla):"
                                + " si vuelve, vuelven las dos leyes que R2 quito");
            }
        }
    }

    /**
     * **Y LA ESCALERA NO HA VUELTO POR LA PUERTA DE ATRAS.** Se borro entera (pase, registro de
     * emisores, arbol, cache, alturas) y su sustituto es la caja a 1 muestra por bloque. Si alguien
     * reintroduce un `orgColaLuz` o un `vColaE` en los shaders de terreno, este test lo dice en vez de
     * dejar que la luz lejana se sume dos veces. (o_-)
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

    private static String leer(Path p) {
        try {
            return Files.readString(p);
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer " + p + ": " + e.getMessage(), e);
        }
    }
}
