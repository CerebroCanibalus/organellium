// [DELTA] S5-V36 (2026-11-24): LA PUERTA DEL MODULO DEL ANILLO.
//
// QUE VIGILA: que `orgModCaja` (el de los DOS includes del campo) NO se escriba como
// `v % m` con un operando que puede ser NEGATIVO. En GLSL el `%` con un operando negativo es
// INDEFINIDO, y glslang/NVIDIA lo compilan como resto SIN SIGNO: medido en la planicie, el slot
// de la seccion (-3,12,1) salia 4833 en vez de 4837 (13 = 0xFFFFFFFD % 20), asi que el horneado
// leia la lista de emisores de OTRA seccion. El sintoma en juego era "solo las 4 secciones con
// x>0 y z>0 tienen luz" y "parches de luz sin fuente", y costo una noche de corridas porque no
// habia NINGUNA puerta sobre esta cuenta.
//
// POR QUE UN TEST DE FUENTE Y NO DE COMPORTAMIENTO: la GPU no esta disponible en JUnit (los
// natives de shaderc se omiten fuera de Windows y no hay device), y el valor constante se pliega
// en compilacion y sale BIEN: el fallo solo aparece con un valor de RUNTIME. Lo que si se puede
// fijar es la FORMA de la funcion (que el operando del `%` sea positivo por construccion) y el
// espejo con Java, que es el contrato que el shader tiene que cumplir. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RingModuloTest {

    /** El include del horneado (define BOX_X/Y/Z y `orgRingSlot`). */
    private static final String ATLAS = "/assets/vulkanmod/shaders/include/organellium_atlas.glsl";
    /** El include de los pases que pintan (ORG_BOX_X/Y/Z y su propia copia). */
    private static final String CAMPO = "/assets/vulkanmod/shaders/include/organellium_field.glsl";
    /** El compute del horneado: aqui no puede quedar una puerta de validez sin contador. */
    private static final String BAKE = "/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh";

    /** @return el texto del recurso del classpath (lo mismo que empaqueta el jar). (o_-) */
    private static String leer(String ruta) {
        try (InputStream in = RingModuloTest.class.getResourceAsStream(ruta)) {
            assertNotNull(in, "falta el recurso " + ruta);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new AssertionError("no pude leer " + ruta, e);
        }
    }

    /** @return el cuerpo de `int orgModCaja(int v, int m) { ... }`, con sus llaves. (o_-) */
    private static String cuerpoOrgModCaja(String fuente, String nombre) {
        int ini = fuente.indexOf("int orgModCaja(int v, int m) {");
        assertTrue(ini >= 0, nombre + ": no encuentro `int orgModCaja(int v, int m)`");
        int i = fuente.indexOf('{', ini);
        int nivel = 0;
        for (int p = i; p < fuente.length(); p++) {
            char c = fuente.charAt(p);
            if (c == '{') {
                nivel++;
            } else if (c == '}') {
                nivel--;
                if (nivel == 0) {
                    return fuente.substring(ini, p + 1);
                }
            }
        }
        throw new AssertionError(nombre + ": llaves sin cerrar en orgModCaja");
    }

    /**
     * @return el cuerpo sin comentarios de linea (el texto explica el defecto y nombra `v % m`:
     *         juzgar sobre el texto crudo seria un falso positivo). (o_-)
     */
    private static String sinComentarios(String cuerpo) {
        return cuerpo.replaceAll("(?m)//.*$", "");
    }

    @Test
    void elModuloDelAnilloNoUsaPorcentajeConSigno() {
        for (String ruta : new String[]{ATLAS, CAMPO}) {
            String cuerpo = cuerpoOrgModCaja(leer(ruta), ruta);
            String codigo = sinComentarios(cuerpo);
            // La forma segura: se suma un multiplo grande ANTES del `%`.
            assertTrue(codigo.contains("m * 524288"),
                    ruta + ": orgModCaja tiene que sumar `m * 524288` antes del modulo (GLSL deja el"
                            + " `%` con operando negativo INDEFINIDO). Cuerpo:\n" + cuerpo);
            // Y el resto se calcula sobre una variable ya positiva.
            assertTrue(codigo.contains("return t % m;"),
                    ruta + ": orgModCaja tiene que devolver `t % m` con `t` positivo. Cuerpo:\n" + cuerpo);
            // Lo que estaba MAL y no puede volver: `v % m` y la correccion de signo posterior.
            assertFalse(codigo.contains("v % m"),
                    ruta + ": `v % m` con `v` negativo es INDEFINIDO en GLSL (el driver lo compila"
                            + " como resto sin signo: -3 % 20 = 13). Cuerpo:\n" + cuerpo);
            assertFalse(codigo.replace(" ", "").contains("r<0?r+m:r"),
                    ruta + ": la correccion `r < 0 ? r + m : r` no salva un resto indefinido."
                            + " Cuerpo:\n" + cuerpo);
        }
    }

    @Test
    void lasDosCopiasDelModuloSonLaMismaCuenta() {
        String a = cuerpoOrgModCaja(leer(ATLAS), ATLAS).replaceAll("(?m)//.*$", "").replaceAll("\\s+", " ");
        String b = cuerpoOrgModCaja(leer(CAMPO), CAMPO).replaceAll("(?m)//.*$", "").replaceAll("\\s+", " ");
        assertEquals(a.trim(), b.trim(),
                "las dos copias de orgModCaja tienen que ser la MISMA cuenta (si divergen, el que"
                        + " escribe y el que lee direccionan slots distintos)");
    }

    @Test
    void elEspejoDeJavaEsFloorMod() {
        // El contrato: el shader tiene que coincidir con `Math.floorMod`, que es lo que usa Java.
        assertEquals(17, Math.floorMod(-3, 20));
        // Y los slots medidos en el banco, que son los que el registro de emisores tiene escritos.
        assertEquals(4837, VoxelOccupancyBuffer.ringSlot(-3, 12, 1));
        assertEquals(4821, VoxelOccupancyBuffer.ringSlot(1, 12, 1));
        assertEquals(5157, VoxelOccupancyBuffer.ringSlot(-3, 12, -3));
        // ((-3 & 15) + 241*20 = 4833) era el valor que salia con el `%` sin signo: NO es el bueno.
        // OJO: `-4 & 15` da 12 (mascara), `Math.floorMod(-4, 20)` da 16 (lo que manda). (o_-)
        assertEquals(16, Math.floorMod(-4, 20));
    }

    @Test
    void elHorneadoNoTienePuertasDeValidezSinContador() {
        String bake = leer(BAKE);
        assertFalse(bake.contains("orgSlotValido"),
                "el horneado no puede leer la validez del slot: el sello de Java ya impide encolar"
                        + " una seccion con datos de otra, y la puerta solo restaba luz EN SILENCIO"
                        + " (landmine 222)");
        assertFalse(bake.contains("#define ORG_VALIDEZ"),
                "si el bake declara el bloque de validez y no lo usa, glslang lo elimina del SPIR-V"
                        + " y el numero de descriptores deja de cuadrar con el bind de Java");
    }

    /**
     * EL FAR TIER TAMBIEN HACE `worldCell % FAR_CELL_*` CON COORDENADAS DE MUNDO (negativas).
     *
     * <p>Hoy NO rompe porque 32, 8 y 32 son POTENCIAS DE DOS: el resto sin signo coincide con
     * `Math.floorMod` (`-3 & 31 == 29 == floorMod(-3, 32)`). Pero si alguien cambia la rejilla del
     * far tier a un tamano que no lo sea, el mismo `%` indefinido vuelve a direccionar celdas
     * ajenas y el sintoma seria el mismo que el "4 de 16" del near tier. Esta puerta lo fija. (x_x)
     */
    @Test
    void laRejillaDelFarTierSigueSiendoPotenciaDeDos() {
        String far = leer("/assets/vulkanmod/shaders/include/organellium_far.glsl");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("const int (FAR_CELL_[XYZ]) = (\\d+);").matcher(far);
        int vistos = 0;
        while (m.find()) {
            int n = Integer.parseInt(m.group(2));
            vistos++;
            assertEquals(0, n & (n - 1),
                    m.group(1) + " = " + n + " NO es potencia de dos: `worldCell % " + n
                            + "` con coordenada negativa es INDEFINIDO en GLSL y dejaria de coincidir"
                            + " con floorMod. Usa la suma de `orgModCaja` o vuelve a una potencia de 2.");
        }
        assertEquals(3, vistos, "no encontre los tres FAR_CELL_* en organellium_far.glsl");
    }
}
