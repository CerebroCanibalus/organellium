// [DELTA] R2 (2026-11-24) LA PUERTA DE LA PROPIEDAD DE LA LUZ DE BLOQUE.
//
// OJO AL NOMBRE: esta clase se llamaba asi porque probaba una RAMPA CONTINUA de autoridad
// (`smoothstep(0, 0.10, nivelN)`). Esa rampa se borro con R2 (`docs/plans/luz-estado-unico.md` 8) y lo
// que se prueba ahora es su sustituta: un CORTE BINARIO por muestra y UNA SOLA LEY entregada. El nombre
// del fichero se conserva porque media docena de documentos lo citan por el, y renombrarlo dejaria esas
// citas mentirosas sin avisar. (x_x)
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
    private static final Path TERRENO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.vsh");
    private static final Path FADE = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh");
    private static final Path TERRENO_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain.fsh");
    private static final Path FADE_FSH = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/terrain/terrain_fade.fsh");

    /** El corte, tal cual el shader: por encima manda LUMINA, por debajo manda vanilla. (o_-) */
    private static final double CORTE = 0.5;

    /** La luz de bloque ENTREGADA por la composicion de R2: UNA de las dos, nunca una mezcla. (o_-) */
    private static double entregado(double nuestra, double vanilla, double cobertura) {
        return cobertura >= CORTE ? nuestra : vanilla;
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
        assertEquals(0.9, entregado(0.8, 0.9, 0.49), 1e-12,
                "y el ultimo tramo del borde de la caja (cobertura por debajo del corte) tambien");
    }

    /**
     * **UNA SOLA LEY: NUNCA LA SUMA.** Se recorre la rejilla de las dos leyes y se exige que el
     * resultado sea IDENTICO a una de ellas. Es la forma de decir "no hay dos luces a la vez" sin
     * depender de ningun umbral ni de ningun acabado. (o_-)
     */
    @Test
    void laComposicionEntregaUnaSolaLeyYNuncaLaSuma() {
        double peorExceso = 0.0;
        for (int v = 0; v <= 40; v++) {
            for (int p = 0; p <= 40; p++) {
                double van = v / 40.0;
                double pro = p / 40.0;
                for (double c : new double[]{0.0, 0.25, CORTE, 0.75, 1.0}) {
                    double e = entregado(pro, van, c);
                    double esperado = c >= CORTE ? pro : van;
                    assertEquals(esperado, e, 1e-12,
                            "cobertura " + c + ": se entrego " + e + " y no una de las dos leyes");
                    peorExceso = Math.max(peorExceso, e - Math.max(van, pro));
                }
            }
        }
        System.out.printf(Locale.ROOT, "[dueno] exceso maximo sobre la mayor de las dos leyes: %.3e%n",
                peorExceso);
        assertTrue(peorExceso <= 1e-12, "la composicion no puede dar mas luz que la mayor de las dos leyes");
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
     * **EL CORTE ESTA EN LOS DOS SHADERS DE TERRENO, Y LAS DOS RAMAS SON LAS MISMAS.**
     *
     * <p>Son dos ficheros (el normal y el del borde/LOD) y un cambio que llega a uno solo miente en la
     * mitad de la pantalla. Y el corte tiene que ser un UMBRAL sobre la cobertura (`fld.a`), no una
     * rampa: una rampa es lo que sumaba las dos leyes en la transicion.</p>
     */
    @Test
    void elCorteEsBinarioYEstaEnLosDosShadersDeTerreno() throws Exception {
        for (Path p : new Path[]{TERRENO, FADE}) {
            String src = leer(p);
            String nombre = p.getFileName().toString();
            assertTrue(src.contains("if (fld.a >= 0.5)"),
                    nombre + ": falta el corte binario de la propiedad (`if (fld.a >= 0.5)`)");
            assertTrue(src.contains("aporte = propio * mix(vec3(1.0), Color.rgb, 0.5);"),
                    nombre + ": la rama NUESTRA tiene que entregar `propio` con el tinte del bloque a"
                            + " media fuerza (al 100 % el agua se apaga, ver el comentario del tinte)");
            assertTrue(src.contains("aporte = Color.rgb * blockTerm;"),
                    nombre + ": la rama de VANILLA tiene que entregar su termino de bloque exacto, con"
                            + " el color del vertice UNA vez");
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
