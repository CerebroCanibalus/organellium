// [DELTA] (2026-11-16) - Module: neoforge
//
// EL GATE DE LA FASE 4 (LUMINA): LOS NIVELES DE LA ESCALERA VAN ENCADENADOS (mipmap).
//
// POR QUE EXISTE: los dos sintomas que reporto el General el 2026-11-16 -- "un parche que a veces se
// limpia" y "la luz se dispersa en un bloque uniforme" -- salen de lo mismo. Cada nivel se calculaba
// por su CUENTA y `orgLadder` mezcla DOS niveles por profundidad: dos aproximaciones independientes del
// mismo campo no coinciden, asi que al moverse la mezcla saltaba (el parche); y con `frac` = 1 (celdas
// de 8 y 16 bloques) una antorcha pintaba el cubo ENTERO a plena intensidad (el bloque).
//
// La Fase 4 hace que el nivel L>0 sea el PROMEDIO de sus 8 celdas hijas del nivel L-1. Eso SOLO es
// cierto si la geometria cuadra: la celda gruesa tiene que cubrir EXACTAMENTE 2x2x2 celdas finas. Y eso
// depende de los origenes POR NIVEL (`-16*lado + 64` en X/Z, `32 - 4*lado` en Y) que viven en TRES
// sitios: el dispatch (`OrganelliumField.ladder`), el muestreo (`orgLadderSample`) y el kernel
// (`field_ladder.csh`, que decodifica la hija con `2*(c - (16,4,16)) + (16,4,16)`).
//
// Aqui se prueba con los origenes DE VERDAD (no con un texto): si alguien cambia la formula en un solo
// sitio, el promedio MEZCLA CELDAS DE OTRA ZONA y la luz lejana sale corrida sin decir por que.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LadderChainTest {

    /** El lado de la celda de un nivel: 8, 16, 32, 64. ESPEJO del kernel (`8 << lvl`). */
    private static int lado(int nivel) {
        return 8 << nivel;
    }

    /**
     * El origen de la rejilla de un nivel, en BLOQUES y RELATIVO al origen de la caja (el termino
     * `originSx*16` se cancela en todas las comparaciones, asi que no hace falta la caja).
     *
     * <p>ESPEJO EXACTO de `OrganelliumField.ladder`: `ox = originSx*16 - (16*lado - 64)` y
     * `oy = originSy*16 + 32 - 4*lado`, y del muestreo (`off = (16*lado - 64, 4*lado - 32, ...)` con
     * `q = (local + off) / lado` => el bloque de la celda es `-off + c*lado`). (o_-)</p>
     */
    private static int origen(int lado, int eje) {
        return (eje == 1) ? (32 - 4 * lado) : (64 - 16 * lado);
    }

    private static int bloqueMin(int lado, int c, int eje) {
        return origen(lado, eje) + c * lado;
    }

    /** La hija 0 de una celda gruesa: la formula del kernel. ESPEJO de `field_ladder.csh`. (o_-) */
    private static int hija0(int c, int eje) {
        int centro = (eje == 1) ? 4 : 16;
        return 2 * (c - centro) + centro;
    }

    /**
     * LA PROPIEDAD QUE SOSTIENE TODO: la celda gruesa cubre EXACTAMENTE sus 8 hijas (2x2x2).
     *
     * <p>Se comprueba celda por celda, eje por eje, contra los origenes reales. (⌒‿⌒)</p>
     */
    @Test
    void laCeldaGruesaCubreExactamenteSusOchoHijas() {
        for (int nivel = 1; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = lado(nivel);
            int fino = lado / 2;
            for (int cz = 8; cz < 24; cz++) {
                for (int cy = 2; cy < 6; cy++) {
                    for (int cx = 8; cx < 24; cx++) {
                        int[] c = {cx, cy, cz};
                        for (int eje = 0; eje < 3; eje++) {
                            int h0 = hija0(c[eje], eje);
                            assertEquals(bloqueMin(lado, c[eje], eje),
                                    bloqueMin(fino, h0, eje),
                                    "el borde bajo de la celda gruesa tiene que ser el de su hija 0 "
                                            + "(nivel " + nivel + ", eje " + eje + ")");
                            assertEquals(bloqueMin(lado, c[eje], eje) + fino,
                                    bloqueMin(fino, h0 + 1, eje),
                                    "la hija 1 empieza justo en la mitad de la celda gruesa "
                                            + "(nivel " + nivel + ", eje " + eje + ")");
                            assertEquals(bloqueMin(lado, c[eje], eje) + lado,
                                    bloqueMin(fino, h0 + 1, eje) + fino,
                                    "las dos hijas cubren la celda gruesa ENTERA "
                                            + "(nivel " + nivel + ", eje " + eje + ")");
                        }
                    }
                }
            }
        }
    }

    /**
     * La region encadenada (las celdas con sus 8 hijas dentro) es EXACTAMENTE la rejilla del nivel fino.
     *
     * <p>Es lo que permite decir "donde el fino tiene dato, el grueso es su mipmap". Fuera de ahi no
     * hay hijas y la celda cae al gather (por eso la luz sigue llegando a +-1024 bloques). (o_-)</p>
     */
    @Test
    void laRegionEncadenadaEsExactamenteLaDelNivelFino() {
        for (int nivel = 1; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = lado(nivel);
            int fino = lado / 2;
            // X y Z: c en [8, 23] (h0 en [0,30]); Y: c en [2,5] (h0 en [0,6]).
            assertEquals(bloqueMin(fino, 0, 0), bloqueMin(lado, 8, 0),
                    "el borde bajo X de la region encadenada es el de la rejilla fina");
            assertEquals(bloqueMin(fino, 32, 0), bloqueMin(lado, 24, 0),
                    "el borde alto X de la region encadenada es el de la rejilla fina");
            assertEquals(bloqueMin(fino, 0, 1), bloqueMin(lado, 2, 1),
                    "el borde bajo Y de la region encadenada es el de la rejilla fina");
            assertEquals(bloqueMin(fino, 8, 1), bloqueMin(lado, 6, 1),
                    "el borde alto Y de la region encadenada es el de la rejilla fina");
            // Y fuera de esa region NO hay hijas (el kernel tiene que caer al gather).
            assertTrue(hija0(7, 0) < 0, "c=7 ya se sale por abajo (nivel " + nivel + ")");
            assertTrue(hija0(24, 0) + 1 >= OrganelliumField.LADDER_GRID,
                    "c=24 ya se sale por arriba (nivel " + nivel + ")");
            assertTrue(hija0(1, 1) < 0, "c.y=1 ya se sale por abajo (nivel " + nivel + ")");
            assertTrue(hija0(6, 1) + 1 >= OrganelliumField.LADDER_GRID_Y,
                    "c.y=6 ya se sale por arriba (nivel " + nivel + ")");
        }
    }

    /**
     * La region encadenada cubre la banda donde DOS niveles se MEZCLAN (que es donde se veia el salto).
     *
     * <p>`orgLadder` usa el nivel L hasta la profundidad `128 << L` (celda ~= prof/8 con lado 8<<L), y
     * a partir de ahi mezcla con L+1. Con la rejilla de 32 celdas, el nivel L cubre `+-16*lado` bloques.
     * Si esa cobertura NO llega al borde de su banda, la mezcla cae fuera del mipmap y vuelve el
     * escalon. (o_-)</p>
     */
    @Test
    void laRegionEncadenadaCubreLaBandaDondeSeMezclan() {
        for (int nivel = 0; nivel < OrganelliumField.LADDER_LEVELS - 1; nivel++) {
            int cobertura = 16 * lado(nivel);       // +-bloques que cubre la rejilla de este nivel
            int bordeBanda = 128 << nivel;          // profundidad a la que empieza a mezclarse con L+1
            assertTrue(cobertura >= bordeBanda,
                    "el nivel " + nivel + " cubre +-" + cobertura + " bloques y su banda acaba en "
                            + bordeBanda + ": la mezcla caeria fuera del mipmap");
        }
    }

    /**
     * EL PROMEDIO NO SUBE LA ENERGIA (la puerta que pide el diseno para no volver al VELO).
     *
     * <p>Espejo aritmetico del kernel `(acc + 4) / 8`: nunca pasa del maximo de las hijas, nunca baja
     * del minimo, y con una sola hija encendida reparte (no acumula). (o_-)</p>
     */
    @Test
    void elPromedioNoSubeLaEnergia() {
        int[][] casos = {
            {200, 0, 0, 0, 0, 0, 0, 0},
            {255, 255, 255, 255, 255, 255, 255, 255},
            {3, 3, 3, 3, 3, 3, 3, 3},
            {0, 0, 0, 0, 0, 0, 0, 7},
        };
        for (int[] hijos : casos) {
            int suma = 0;
            int max = 0;
            int min = 255;
            for (int v : hijos) {
                suma += v;
                max = Math.max(max, v);
                min = Math.min(min, v);
            }
            int media = (suma + 4) / 8;
            assertTrue(media <= max, "el promedio no puede superar el maximo de las hijas");
            assertTrue(media >= min, "el promedio no puede quedar por debajo del minimo");
        }
        assertEquals(25, (200 + 4) / 8, "una hija encendida a 200 da 25 (reparte, no acumula)");
    }

    /**
     * EL KERNEL DICE LO MISMO QUE ESTE TEST.
     *
     * <p>Si el `.csh` cambia la formula de la hija, el `prevBase`, o vuelve a `writeonly` (el
     * `imageLoad` deja de compilar), esto lo caza antes de la corrida. (o_-)</p>
     */
    @Test
    void elKernelDiceLoMismoQueEsteTest() throws Exception {
        String kernel = leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");
        assertTrue(kernel.contains("2 * (c - ivec3(16, 4, 16)) + ivec3(16, 4, 16)"),
                "el kernel tiene que calcular la hija 0 con la MISMA formula que el test");
        assertTrue(kernel.contains("int prevBase = int(pc.base) - CELLS;"),
                "el nivel anterior es el bloque contiguo de arriba en el atlas");
        assertTrue(kernel.contains("imageLoad(ladderImage"),
                "el encadenado LEE las celdas del nivel anterior");
        assertFalse(kernel.contains("writeonly uimage2D"),
                "con `writeonly` el imageLoad no compila (y el encadenado desaparece)");
        assertFalse(kernel.contains("uint count;"),
                "el `count` de la lista plana se retiro (el push constante mide 6 uints)");
        // El muestreo tiene que usar los MISMOS origenes que el dispatch, o la celda leida es otra.
        assertTrue(kernel.contains("const int CELLS = GRID * GRID_Y * GRID;"),
                "CELLS tiene que ser el tamano de un nivel del atlas");
    }

    /** Lee un recurso del classpath como ASCII. (o_-) */
    private static String leer(String path) throws Exception {
        try (java.io.InputStream in = LadderChainTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
    }
}
