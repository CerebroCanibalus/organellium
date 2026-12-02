// [DELTA] (2026-11-17, noche 9) - Module: neoforge
//
// LA PUERTA DEL REBOTE FINO (F15: la luz indirecta con color, docs/plans/luz-calidad.md §3).
//
// QUE FIJA, LAS CUATRO PUERTAS DEL DISEÑO (una sala cerrada con una antorcha):
//   (a) el aire junto a una superficie iluminada tiene luz indirecta > 0 (y el aire que no toca
//       ninguna superficie, 0: la luz indirecta nace en las PAREDES, no en el aire);
//   (b) el TONO del rebote sigue al ALBEDO del suelo (gris != rojo);
//   (c) el rebote NO atraviesa el muro (la sala de al lado sigue a 0);
//   (d) la energia de una sala cerrada CONVERGE entre iteraciones (no se autoalimenta).
//
// TODO OFFLINE y con el MOTOR REAL: la luz directa de la sala de mentira la calcula
// `VoxelOcclusion.transmitencia` (el mismo march que el horneado), asi que lo que la puerta prueba es
// lo que el juego va a hacer. El transportista (el splat de la GPU) tiene su espejo textual al final.
//
// ASCII puro. (⌒‿⌒)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import org.junit.jupiter.api.Test;

class ReboteFinoTest {

    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");

    // ---- LA SALA DE MENTIRA (9x5x9, el muro divisorio de DOS bloques en x=5..6) ----

    private static final int SX = 9;
    private static final int SY = 5;
    private static final int SZ = 9;
    /** La antorcha: en el suelo del OESTE, nivel 6 => su luz directa llega a manhattan <= 6, SIN ocluirse. */
    private static final int[] ANTORCHA = {3, 1, 4};
    private static final int NIVEL = 6;

    /** El albedo de PIEDRA: gris (MapColor.COLOR_STONE ~ 0x767676). */
    private static final int[] PIEDRA = PaseLuz.albedoDe(0x767676);
    /** El albedo de REDSTONE: rojo puro (MapColor.COLOR_RED = 0xFF0000) - el contraste maximo. */
    private static final int[] ROJO = PaseLuz.albedoDe(0xFF0000);

    /**
     * La sala: bordes y muro divisorio solidos, aire dentro, y la LUZ DIRECTA calculada con el MOTOR
     * REAL (`VoxelOcclusion.transmitencia`, el mismo march del horneado): una muestra solida la ve la
     * antorcha solo si el rayo no cruza otro solido y esta a su alcance.
     */
    private static final class Sala {
        final boolean[][][] solido = new boolean[SX][SY][SZ];
        final int[][][][] albedo = new int[SX][SY][SZ][];
        final int[][][][] luz = new int[SX][SY][SZ][];
        final int[][][][] rebote = new int[SX][SY][SZ][];

        /** La sala como predicado de opacidad (el mismo que consume el march real). */
        final VoxelOcclusion.Opacidad opacidad = (x, y, z) -> dentro(x, y, z)
                ? (solido[x][y][z] ? 3 : 0)
                : 0;

        private static boolean dentro(int x, int y, int z) {
            return x >= 0 && y >= 0 && z >= 0 && x < SX && y < SY && z < SZ;
        }

        Sala(int[] suelo) {
            for (int x = 0; x < SX; x++) {
                for (int y = 0; y < SY; y++) {
                    for (int z = 0; z < SZ; z++) {
                        boolean borde = x == 0 || x == SX - 1 || y == 0 || y == SY - 1 || z == 0 || z == SZ - 1;
                        boolean muro = x == 5 || x == 6;
                        if (borde || muro) {
                            solido[x][y][z] = true;
                            albedo[x][y][z] = suelo;
                        }
                    }
                }
            }
            // la luz directa: el mismo march del horneado (del EMISOR a la muestra, con transmitencia)
            for (int x = 0; x < SX; x++) {
                for (int y = 0; y < SY; y++) {
                    for (int z = 0; z < SZ; z++) {
                        if (!solido[x][y][z]) {
                            continue;
                        }
                        int d = Math.abs(x - ANTORCHA[0]) + Math.abs(y - ANTORCHA[1]) + Math.abs(z - ANTORCHA[2]);
                        if (d > NIVEL) {
                            continue;
                        }
                        int tr = VoxelOcclusion.transmitencia(opacidad,
                                ANTORCHA[0], ANTORCHA[1], ANTORCHA[2], x, y, z, false);
                        if (tr == 0) {
                            continue;                       // la antorcha no la ve
                        }
                        int w = (NIVEL - d) * 255 / NIVEL;
                        luz[x][y][z] = new int[]{w * 200 / 255, w * 130 / 255, w * 40 / 255};
                    }
                }
            }
        }

        /** Los 6 vecinos de una muestra: su luz y su albedo (luz null = el vecino es AIRE). */
        void vecinos(int x, int y, int z, int[][] luzOut, int[][] albOut) {
            int[][] d = {{1, 0, 0}, {-1, 0, 0}, {0, 1, 0}, {0, -1, 0}, {0, 0, 1}, {0, 0, -1}};
            for (int i = 0; i < 6; i++) {
                int nx = x + d[i][0];
                int ny = y + d[i][1];
                int nz = z + d[i][2];
                luzOut[i] = dentro(nx, ny, nz) && solido[nx][ny][nz] ? luz[nx][ny][nz] : null;
                albOut[i] = dentro(nx, ny, nz) ? albedo[nx][ny][nz] : null;
            }
        }

        /** Una iteracion del rebote sobre todas las muestras. */
        void iterar(int k255) {
            int[][] lv = new int[6][];
            int[][] av = new int[6][];
            for (int x = 0; x < SX; x++) {
                for (int y = 0; y < SY; y++) {
                    for (int z = 0; z < SZ; z++) {
                        vecinos(x, y, z, lv, av);
                        rebote[x][y][z] = PaseLuz.reboteFino(lv, av, k255);
                    }
                }
            }
        }
    }

    /**
     * (a) EL AIRE JUNTO A UNA SUPERFICIE ILUMINADA RECIBE REBOTE, Y SOLO AHI.
     *
     * <p>La capa de aire pegada al techo recibe el rebote de la cara del techo; la capa del MEDIO
     * (rodeada de aire por los seis lados) no recibe NADA. Es el contrato del rebote: la luz indirecta
     * nace en las SUPERFICIES, no en el aire. (⌒‿⌒)</p>
     */
    @Test
    void elAireJuntoAUnaSuperficieIluminadaRecibeReboteYSoloAhi() {
        Sala s = new Sala(PIEDRA);
        s.iterar(PaseLuz.REBOTE_FINO_K);
        int[] juntoAlTecho = s.rebote[3][3][4];        // su vecino de arriba es el techo, iluminado
        int[] capaMedia = s.rebote[3][2][4];            // sus 6 vecinos son AIRE
        System.out.printf(Locale.ROOT,
                "[rebote] junto al techo (3,3,4): (%d,%d,%d); capa media (3,2,4): (%d,%d,%d)%n",
                juntoAlTecho[0], juntoAlTecho[1], juntoAlTecho[2],
                capaMedia[0], capaMedia[1], capaMedia[2]);
        assertTrue(juntoAlTecho[0] + juntoAlTecho[1] + juntoAlTecho[2] > 0,
                "el aire a 1 bloque de una superficie iluminada tiene que recibir REBOTE: sin el, la"
                        + " luz indirecta no existe y la sala es directa o negra");
        assertEquals(0, capaMedia[0] + capaMedia[1] + capaMedia[2],
                "la capa de aire rodeada de aire no recibe nada (el rebote nace en las superficies):"
                        + " si recibiera, la luz viajaria por el aire sin rebote y creceria sola");
    }

    /**
     * (b) G7b: **EL MATERIAL NO TIENE CROMA; EL TONO ES EL DE LA LUZ.**
     *
     * <p>[DELTA] LUMINA 2.0 P6 (2026-11-18) ESTA PUERTA DECIA LO CONTRARIO y estaba MIDIENDO EL DEFECTO:
     * exigia que el redstone devolviera ROJO puro (G=B=0), o sea que el material tiñera la luz. El
     * General lo pidio al reves ("el material no debe teñir mucho; el tono se conserva") y G7b lo fija
     * en dE &lt;= 0,02: la misma luz sobre PIEDRA y sobre REDSTONE tiene que dar el MISMO croma, y lo
     * unico que puede cambiar es la MAGNITUD (la reflectancia escalar del material).</p>
     */
    @Test
    void elMaterialNoTieneCromaYElTonoEsElDeLaLuz() {
        Sala piedra = new Sala(PIEDRA);
        piedra.iterar(PaseLuz.REBOTE_FINO_K);
        Sala rojo = new Sala(ROJO);
        rojo.iterar(PaseLuz.REBOTE_FINO_K);
        int[] rp = piedra.rebote[3][1][4];              // sobre el suelo, a 1 bloque de la antorcha
        int[] rr = rojo.rebote[3][1][4];
        System.out.printf(Locale.ROOT,
                "[rebote] PIEDRA: (%d,%d,%d) croma=%.3f/%.3f/%.3f ; REDSTONE: (%d,%d,%d) croma=%.3f/%.3f/%.3f%n",
                rp[0], rp[1], rp[2], croma(rp)[0], croma(rp)[1], croma(rp)[2],
                rr[0], rr[1], rr[2], croma(rr)[0], croma(rr)[1], croma(rr)[2]);
        // El CROMA se mide a escala completa: en la sala la luz es tan debil (2,1,0) que el REDONDEO
        // a entero mata el azul y el croma pareceria distinto por cuantizacion, no por la ley.
        // (Landmine de instrumento: se mide la ley con luz de sobra y la magnitud con la sala real.)
        int[][] luzLlena = new int[6][];
        int[][] albPiedra = new int[6][];
        int[][] albRojo = new int[6][];
        for (int i = 0; i < 6; i++) {
            luzLlena[i] = new int[]{255, 160, 60};          // el ambar de una antorcha, a tope
            albPiedra[i] = PIEDRA;
            albRojo[i] = ROJO;
        }
        int[] pl = PaseLuz.reboteFino(luzLlena, albPiedra, PaseLuz.REBOTE_FINO_K);
        int[] rl = PaseLuz.reboteFino(luzLlena, albRojo, PaseLuz.REBOTE_FINO_K);
        double[] cp = croma(pl);
        double[] cr = croma(rl);
        System.out.printf(Locale.ROOT, "[rebote] a tope: PIEDRA (%d,%d,%d) croma=%.3f/%.3f/%.3f ;"
                        + " REDSTONE (%d,%d,%d) croma=%.3f/%.3f/%.3f%n",
                pl[0], pl[1], pl[2], cp[0], cp[1], cp[2], rl[0], rl[1], rl[2], cr[0], cr[1], cr[2]);
        for (int c = 0; c < 3; c++) {
            assertTrue(Math.abs(cp[c] - cr[c]) <= 0.03, String.format(Locale.ROOT,
                    "G7b: el material no puede cambiar el croma del rebote (canal %d: %.3f contra %.3f)",
                    c, cp[c], cr[c]));
        }
        // (a escala completa, que es donde el redondeo no borra un canal de 1/255)
        assertTrue(pl[2] > 0, "el tono de la luz (ambar de la antorcha) tiene que seguir en el AZUL:");
        assertTrue(rl[2] > 0, "tambien sobre redstone: el material ya no puede apagar un canal");
        // La MAGNITUD si cambia, y con la reflectancia escalar: redstone (luma 0,30) < piedra (0,46)
        long lp = rp[0] + rp[1] + rp[2];
        long lr = rr[0] + rr[1] + rr[2];
        System.out.printf(Locale.ROOT, "[rebote] magnitud piedra=%d redstone=%d%n", lp, lr);
        assertTrue(lr < lp, "el redstone refleja MENOS que la piedra (0,30 de luma contra 0,46): lo"
                + " unico que el material decide es CUANTO devuelve");
    }

    /** El croma normalizado (cada canal dividido por el maximo): lo que NO puede cambiar el material. */
    private static double[] croma(int[] rgb) {
        double m = Math.max(1, Math.max(rgb[0], Math.max(rgb[1], rgb[2])));
        return new double[]{rgb[0] / m, rgb[1] / m, rgb[2] / m};
    }

    /** La reflectancia escalar es la LUMA del albedo: sin croma y en 0..1. */
    @Test
    void laReflectanciaEsEscalarYEstaEnCeroUno() {
        double piedra = PaseLuz.reflectancia(PIEDRA);
        double rojo = PaseLuz.reflectancia(ROJO);
        double blanco = PaseLuz.reflectancia(new int[]{255, 255, 255});
        System.out.printf(Locale.ROOT, "[rebote] reflectancia: piedra=%.3f redstone=%.3f blanco=%.3f%n",
                piedra, rojo, blanco);
        assertTrue(piedra > 0.3 && piedra < 0.6, "la piedra anda por 0,46 de reflectancia");
        assertEquals(1.0, blanco, 1.0e-6, "el blanco refleja todo (y es el tope: no puede pasar de 1)");
        assertEquals(0.299, rojo, 1.0e-3, "el rojo puro aporta SOLO su luma (0,299), no 1.0");
    }

    /** (c) EL REBOTE NO ATRAVIESA EL MURO: la sala del Este sigue a 0. */
    @Test
    void elReboteNoAtraviesaElMuro() {
        Sala s = new Sala(PIEDRA);
        s.iterar(PaseLuz.REBOTE_FINO_K);
        int[] este = s.rebote[7][2][4];
        System.out.printf(Locale.ROOT, "[rebote] sala del ESTE (7,2,4): rebote=(%d,%d,%d)%n",
                este[0], este[1], este[2]);
        assertEquals(0, este[0] + este[1] + este[2],
                "el rebote se recolecta DESDE vecinos solidos, y con el march real la cara Este del"
                        + " muro no recibe luz (la antorcha no la ve): nada cruza");
        // LIMITE DECLARADO: un muro de UN bloque comparte texel entre sus dos caras, y el rebote de
        // su cara iluminada se cuela en un texel (1/255, medido). Los muros de verdad son de 2+.
    }

    /**
     * (d) UNA SALA CERRADA CONVERGE: EL INCREMENTO DE ENERGIA DECRECE ITERACION A ITERACION.
     *
     * <p><b>EL MODELO ES EL DEL MOTOR</b>: la luz DIRECTA (`luz`) es fija -es lo que el horneado deja
     * en el atlas-, y lo que crece es la INDIRECTA acumulada: cada iteracion junta el rebote de
     * {@code luz + indirecta} de los vecinos. La serie de pasos tiene que decaer geometricamente
     * (razon {@code FACTOR x albedo ~ 0,11}).</p>
     *
     * <p><b>OJO AL ACUMULADOR INGENUO</b> (landmine del modelo, medido): sumar el rebote a la luz
     * directa SIN restar lo reflejado duplica la energia -cada superficie queda con SU luz y ademas
     * emite una copia- => los deltas crecen como (1+kA)^n y parece que "no converge". La convergencia
     * es una propiedad del ping-pong sobre la fuente fija, que es lo que hace el motor (el rebote
     * NUNCA entra en el atlas del horneado). (o_O)</p>
     */
    @Test
    void laEnergiaConvergeEntreIteraciones() {
        Sala s = new Sala(PIEDRA);
        // la INDIRECTA acumulada: lo unico que puede crecer (la directa es fija, como en el atlas)
        int[][][][] indirecta = new int[SX][SY][SZ][];
        for (int x = 0; x < SX; x++) {
            for (int y = 0; y < SY; y++) {
                for (int z = 0; z < SZ; z++) {
                    indirecta[x][y][z] = new int[3];
                }
            }
        }
        long[] deltas = new long[11];
        long prev = 0;
        for (int it = 0; it < 11; it++) {
            // una iteracion del rebote sobre luz DIRECTA + la indirecta ya acumulada
            for (int x = 0; x < SX; x++) {
                for (int y = 0; y < SY; y++) {
                    for (int z = 0; z < SZ; z++) {
                        int[][] lv = new int[6][];
                        int[][] av = new int[6][];
                        s.vecinos(x, y, z, lv, av);
                        for (int i = 0; i < 6; i++) {
                            if (lv[i] == null) {
                                continue;
                            }
                            for (int c = 0; c < 3; c++) {
                                lv[i][c] = Math.min(255, lv[i][c] + indirecta[x + DX[i]][y + DY[i]][z + DZ[i]][c]);
                            }
                        }
                        s.rebote[x][y][z] = PaseLuz.reboteFino(lv, av, PaseLuz.REBOTE_FINO_K);
                    }
                }
            }
            // el rebote de esta iteracion pasa a la indirecta (el aire/superficie la contiene)
            long e = 0;
            for (int x = 0; x < SX; x++) {
                for (int y = 0; y < SY; y++) {
                    for (int z = 0; z < SZ; z++) {
                        int[] r = s.rebote[x][y][z];
                        for (int c = 0; c < 3; c++) {
                            indirecta[x][y][z][c] = Math.min(255, indirecta[x][y][z][c] + r[c]);
                            e += r[c];
                        }
                    }
                }
            }
            deltas[it] = e - prev;
            prev = e;
        }
        long max = 0;
        for (long d : deltas) {
            max = Math.max(max, d);
        }
        System.out.printf(Locale.ROOT,
                "[rebote] deltas: %d %d %d %d %d %d ... %d %d (max %d)%n",
                deltas[0], deltas[1], deltas[2], deltas[3], deltas[4], deltas[5],
                deltas[9], deltas[10], max);
        // (1) ANTI-DIVERGENCIA: la onda puede crecer al principio (recorre la sala), no mas que 3x.
        assertTrue(max <= deltas[0] * 3, String.format(Locale.ROOT,
                "el paso maximo de energia (%d) no puede mas que triplicar el primero (%d): la sala"
                        + " se esta autoalimentando", max, deltas[0]));
        // (2) AL EQUILIBRIO el paso vuelve a bajar y queda por debajo del arranque.
        assertTrue(deltas[10] <= deltas[0], String.format(Locale.ROOT,
                "al equilibrio el paso (%d) tiene que quedar bajo el arranque (%d): si no, sigue"
                        + " llenandose", deltas[10], deltas[0]));
        // (3) Y el final DECRECE (convergencia, no meseta).
        assertTrue(deltas[10] <= deltas[9] + 1, String.format(Locale.ROOT,
                "el paso final (%d) tiene que decrecer desde el anterior (%d): la convergencia se"
                        + " detuvo", deltas[10], deltas[9]));
    }

    /** Los seis desplazamientos de vecino, en el MISMO orden que `Sala.vecinos`. */
    private static final int[] DX = {1, -1, 0, 0, 0, 0};
    private static final int[] DY = {0, 0, 1, -1, 0, 0};
    private static final int[] DZ = {0, 0, 0, 0, 1, -1};

    private static long energia(Sala s) {
        long e = 0;
        for (int x = 0; x < SX; x++) {
            for (int y = 0; y < SY; y++) {
                for (int z = 0; z < SZ; z++) {
                    int[] r = s.rebote[x][y][z];
                    e += r[0] + r[1] + r[2];
                }
            }
        }
        return e;
    }

    /** EL ESPEJO: la formula del splat es la misma (textual), o la GPU no es esta ley. */
    @Test
    void elSplatTieneLaMismaFormula() throws IOException {
        String glsl = new String(Files.readAllBytes(SPLAT), StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertTrue(glsl.contains("reboteFinoK"),
                "el splat tiene que llevar el peso del rebote fino en el push constant (`reboteFinoK`)");
        assertTrue(glsl.contains("dot(vec3(alb.rgb), LUMA) / 255.0"),
                "la reflectancia del rebote es ESCALAR (la luma del albedo), como"
                        + " `PaseLuz.reflectancia`: si un lado cambia, el otro");
        assertTrue(glsl.contains("/(6.0 * 255.0)") || glsl.contains("/ (6.0 * 255.0)"),
                "la media del rebote fino es sobre los 6 vecinos, como PaseLuz.reboteFino");
        assertTrue(glsl.contains("* farAllowed;"),
                "y el rebote RESPETA la autoridad del near tier (`farAllowed`): sin eso suma encima de"
                        + " la luz directa y la energia crece (el +125 % medido el 17)");
    }

    /**
     * **EL PUSH CONSTANT DEL SPLAT SON 9 UINTS, Y LA MASCARA YA NO ESTA AHI.**
     *
     * <p>MEDIDO (al implementar F15): anadir un miembro al struct del GLSL y no al buffer de Java deja
     * un miembro leyendo 4 bytes corrida y el descriptor sin sentido. No hay error de compilacion y no
     * hay excepcion: solo basura. Los dos lados se cuentan aqui.</p>
     *
     * <p>[DELTA] LUMINA PERF (2026-12-02): la mascara (250 uints = 1.000 B) viajaba en este push, y el
     * minimo garantizado por la API son 128 B. Ahora vive en un SSBO (binding 10) y el struct se queda
     * en los 9 uints de parametros (`giOn` entro el 02-12: con la GI apagada el shader no puede leer su imagen de 1x1). Esta puerta vigila las dos cosas: el numero y que la mascara NO
     * vuelva al push. (^_^)</p>
     */
    @Test
    void elPushConstantDelSplatSonNueveUintsYLaMascaraVaEnBuffer() throws IOException {
        String glsl = new String(Files.readAllBytes(SPLAT), StandardCharsets.UTF_8).replace("\r\n", "\n");
        int ini = glsl.indexOf("uniform SplatPush {");
        int fin = glsl.indexOf("} pc;", ini);
        assertTrue(ini > 0 && fin > ini, "no encuentro el struct SplatPush del splat");
        int uints = 0;
        for (String linea : glsl.substring(ini, fin).split("\n")) {
            String l = linea.trim();
            if (l.startsWith("//") || l.isEmpty() || l.startsWith("layout")) {
                continue;
            }
            // Un array aqui es la mascara volviendo al push: no cabe en el minimo (128 B).
            assertFalse(l.contains("["), "un array en el push del splat: si es la mascara, va en el"
                    + " buffer (binding 10); si es otro dato, mira el limite de 128 B. Linea: " + l);
            if (l.endsWith(";") && (l.startsWith("uint ") || l.startsWith("int ") || l.startsWith("float "))) {
                uints++;
            }
        }
        System.out.printf(Locale.ROOT, "[rebote] el push constant del splat: %d uints (%d bytes)%n",
                uints, uints * 4);
        // orgX, orgY, orgZ, count, kFar, bounceScale, strict, reboteFinoK, giOn
        assertEquals(9, uints, "el struct del push constant del splat son los 9 uints de parametros:"
                + " orgX, orgY, orgZ, count, kFar, bounceScale, strict, reboteFinoK, giOn. La mascara NO va"
                + " aqui (son 250 uints contra un minimo garantizado de 128 B)");
        // Y el buffer de la mascara, declarado en el mismo shader.
        assertTrue(glsl.contains("readonly buffer SuciosMask"), "el splat tiene que declarar el buffer"
                + " de la mascara de tiles sucios (`SuciosMask`)");
        assertTrue(glsl.contains("uint sucios[];"), "el array del buffer es de tamano RUNTIME: el"
                + " tamano lo pone Java desde SLOTS (asi la caja puede crecer)");
    }
}
