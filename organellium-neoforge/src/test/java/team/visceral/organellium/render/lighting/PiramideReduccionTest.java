// [DELTA] P2 LUMINA-P (2026-11-17): LA PUERTA DE LA REDUCCION (la aritmetica del kernel).
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **REDUCIR NO PUEDE INVENTAR NI PERDER LUZ, Y EL ALFA SE HEREDA EN MAXIMO.**
 *
 * <p>La piramide solo sirve si su aritmetica es aburrida: un campo uniforme tiene que seguir uniforme
 * al bajar de nivel (si no, cada nivel se apagaria un poco y en cuatro niveles la luz gruesa seria
 * basura), y un solo voxel encendido tiene que repartirse en 1/8 por nivel (si no, el nivel grueso
 * "inventa" luz donde no hay).</p>
 *
 * <p>Y el ALFA es otra cosa: es la COBERTURA ("hay emisor que alcanza"), no una magnitud. Se hereda
 * en <b>MAXIMO</b>: si un solo hijo esta cubierto, el padre lo esta. Promediarla dejaria al padre en
 * 128 y abriria el candado del far tier (`a == 0`) donde no debe, que es como la luz atravesaba los
 * muros en el bug de 2026-10-21.</p>
 *
 * <p>ESPEJO de `field_reduce.csh`: media de los 8 con redondeo (`+4`), alfa en `max`. (⌒‿⌒)</p>
 */
class PiramideReduccionTest {

    private static final Path KERNEL = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_reduce/field_reduce.csh");

    /** La reduccion del kernel, en CPU: cubo `d^3` de uvec4 a `(d/2)^3`, media + alfa maximo. */
    private static int[][][][] reducir(int[][][][] src) {
        int d = src.length;
        int h = d / 2;
        int[][][][] dst = new int[h][h][h][4];
        for (int y = 0; y < h; y++) {
            for (int z = 0; z < h; z++) {
                for (int x = 0; x < h; x++) {
                    int sr = 0;
                    int sg = 0;
                    int sb = 0;
                    int amax = 0;
                    for (int k = 0; k < 8; k++) {
                        int[] v = src[y * 2 + ((k >> 1) & 1)][z * 2 + (k & 1)][x * 2 + ((k >> 2) & 1)];
                        sr += v[0];
                        sg += v[1];
                        sb += v[2];
                        amax = Math.max(amax, v[3]);
                    }
                    dst[y][z][x] = new int[]{(sr + 4) / 8, (sg + 4) / 8, (sb + 4) / 8, amax};
                }
            }
        }
        return dst;
    }

    private static int[][][][] cubo(int d, int r, int g, int b, int a) {
        int[][][][] c = new int[d][d][d][4];
        for (int y = 0; y < d; y++) {
            for (int z = 0; z < d; z++) {
                for (int x = 0; x < d; x++) {
                    c[y][z][x] = new int[]{r, g, b, a};
                }
            }
        }
        return c;
    }

    /**
     * **UN CAMPO UNIFORME NO CAMBIA AL BAJAR CUATRO NIVELES.** Es el criterio de que la reduccion no
     * deriva: si cada nivel perdiera un 1 %, la luz gruesa seria un 4 % mas oscura que la fina y la
     * frontera entre niveles se veria como un escalon de brillo.
     */
    @Test
    void unCampoUniformeSobreviveCuatroNivelesSinCambiar() {
        int[][][][] c = cubo(16, 200, 120, 60, 255);
        for (int nivel = 1; nivel <= 4; nivel++) {
            c = reducir(c);
            int[] v = c[0][0][0];
            assertEquals(200, v[0], "rojo tras el nivel " + nivel);
            assertEquals(120, v[1], "verde tras el nivel " + nivel);
            assertEquals(60, v[2], "azul tras el nivel " + nivel);
            assertEquals(255, v[3], "alfa tras el nivel " + nivel);
        }
        System.out.println("[piramide] uniforme 200/120/60 -> 4 niveles: intacto");
    }

    /**
     * **UN SOLO VOXEL ENCENDIDO SE REPARTE EN 1/8 POR NIVEL.** La energia se conserva (con el
     * redondeo de 1/256): no aparece luz donde no la habia ni se pierde donde la habia.
     */
    @Test
    void unVoxelEncendidoSeReparteSinInventarLuz() {
        int[][][][] c = cubo(16, 0, 0, 0, 0);
        c[3][5][7] = new int[]{255, 255, 255, 255};
        int[][][][] l1 = reducir(c);
        int suma = 0;
        for (int y = 0; y < 8; y++) {
            for (int z = 0; z < 8; z++) {
                for (int x = 0; x < 8; x++) {
                    suma += l1[y][z][x][0];
                }
            }
        }
        System.out.printf(Locale.ROOT, "[piramide] un voxel a 255 en L1: suma de los 8 hijos = %d%n", suma);
        // (255 + 4) / 8 = 32 en un solo hijo; los otros siete valen 0.
        assertEquals(32, suma, "255/8 = 31,9 -> 32 con redondeo, en UN hijo y no repartido");
        assertEquals(255, l1[1][2][3][3], "y el alfa del hijo que lo contiene es 255");
    }

    /**
     * **EL ALFA SE HEREDA EN MAXIMO.** Un solo hijo cubierto deja al padre cubierto. Es lo que impide
     * que el candado del far tier se abra en mitad de un charco.
     */
    @Test
    void elAlfaDelPadreEsElMaximoDeSusHijos() {
        int[][][][] c = cubo(16, 10, 10, 10, 0);
        c[0][0][0][3] = 255;                       // UN solo hijo cubierto entre 4096
        int[][][][] l1 = reducir(c);
        assertEquals(255, l1[0][0][0][3], "el padre tiene que estar cubierto: se hereda en maximo");
        // Y el promedio del RGB no se contamina del alfa: sigue siendo el de los hijos.
        System.out.printf(Locale.ROOT, "[piramide] alfa maximo: padre=%d (hijo cubierto=255)%n",
                l1[0][0][0][3]);
    }

    /** El kernel y este espejo tienen que decir lo mismo (redondeo y maximo, no al reves). */
    @Test
    void elKernelUsaLaMismaAritmetica() {
        String csh;
        try {
            csh = Files.readString(KERNEL);
        } catch (java.io.IOException e) {
            throw new AssertionError("no se pudo leer el kernel: " + e.getMessage(), e);
        }
        assertTrue(csh.contains("(acc + uvec3(4u)) / uvec3(8u)"),
                "la media tiene que llevar el +4 de redondeo: sin el, cada nivel pierde medio punto");
        assertTrue(csh.contains("amax = max(amax, v.a)"),
                "el alfa se hereda en MAXIMO");
        assertTrue(csh.contains("uvec4(avg, amax)"),
                "y se escribe como alfa del padre");
    }
}
