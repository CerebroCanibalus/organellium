// [DELTA] (2026-11-16) - Module: neoforge
//
// EL GATE DE LA CADENA (LUMINA, la luz lejana).
//
// POR QUE EXISTE: la luz lejana se rompio TRES veces seguidas (parpadeo -> parche -> "lugares que se
// iluminan") porque tenia cuatro capas y cuatro niveles independientes: cada frontera era una costura.
// La cadena las junta: cada nivel es la version BORROSA del anterior, y el gather es la MISMA magnitud
// (promedio de volumen) que ese promedio.
//
// ESTE TEST FIJA LAS TRES COSAS QUE HACEN QUE NO HAYA COSTURA, y que son faciles de romper sin darse
// cuenta:
//   1. GEOMETRIA: la celda gruesa cubre EXACTAMENTE 2x2x2 hijas (con los origenes de verdad: si se
//      toca la formula del origen en Java o en el kernel, el promedio mezcla celdas de otra zona).
//   2. ESCALA: el gather es `promedio de los 8 sub-centros` y NO lleva `frac` (el `frac` cambiaba por
//      nivel -- 1, 1, 0.82, 0.10 -- y era un salto de brillo garantizado entre niveles).
//   3. MUESTREO: el fin de la rejilla de cada nivel cae donde acaba su banda (`+64` = medio ancho de
//      la caja). Sin eso, el desvanecido del borde apaga una franja que todavia se usa: anillo oscuro.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LadderChainTest {

    /** El lado de la celda de un nivel: 8, 16, 32, 64. ESPEJO del kernel (`8 << lvl`). (o_-) */
    private static int lado(int nivel) {
        return 8 << nivel;
    }

    /**
     * El origen de la rejilla de un nivel, en BLOQUES y RELATIVO al origen de la caja (el termino
     * `originSx*16` se cancela en todas las comparaciones).
     *
     * <p>ESPEJO de `OrganelliumField.ladder` (`-16*lado + 64` en X/Z, `32 - 4*lado` en Y) y del
     * muestreo (`off = 16*lado - 64`, `q = (local + off)/lado`). (o_-)</p>
     */
    private static int origen(int lado, int eje) {
        // [DELTA] (2026-11-16) atado a la REJILLA, no a 32: el origen centra la rejilla (GRID/2 celdas)
        // sobre la caja. Con 64 celdas son 32*lado, no 16*lado.
        return (eje == 1)
                ? (32 - (OrganelliumField.LADDER_GRID_Y / 2) * lado)
                : (64 - (OrganelliumField.LADDER_GRID / 2) * lado);
    }

    private static int bloqueMin(int lado, int c, int eje) {
        return origen(lado, eje) + c * lado;
    }

    /** La hija 0 de una celda gruesa: la formula del kernel. ESPEJO de `field_ladder.csh`. (o_-) */
    private static int hija0(int c, int eje) {
        int centro = (eje == 1) ? OrganelliumField.LADDER_GRID_Y / 2 : OrganelliumField.LADDER_GRID / 2;
        return 2 * (c - centro) + centro;
    }

    /**
     * LA PROPIEDAD QUE SOSTIENE LA HERENCIA: la celda gruesa cubre EXACTAMENTE sus 8 hijas (2x2x2).
     *
     * <p>Celda por celda, eje por eje, contra los origenes reales. (⌒‿⌒)</p>
     */
    @Test
    void laCeldaGruesaCubreExactamenteSusOchoHijas() {
        int g4 = OrganelliumField.LADDER_GRID / 4;
        int gy4 = OrganelliumField.LADDER_GRID_Y / 4;
        for (int nivel = 1; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = lado(nivel);
            int fino = lado / 2;
            for (int cz = g4; cz < 3 * g4; cz++) {
                for (int cy = gy4; cy < 3 * gy4; cy++) {
                    for (int cx = g4; cx < 3 * g4; cx++) {
                        int[] c = {cx, cy, cz};
                        for (int eje = 0; eje < 3; eje++) {
                            int h0 = hija0(c[eje], eje);
                            assertEquals(bloqueMin(lado, c[eje], eje),
                                    bloqueMin(fino, h0, eje),
                                    "el borde bajo de la celda gruesa tiene que ser el de su hija 0 "
                                            + "(nivel " + nivel + ", eje " + eje + ")");
                            assertEquals(bloqueMin(lado, c[eje], eje) + fino,
                                    bloqueMin(fino, h0 + 1, eje),
                                    "la hija 1 empieza en la mitad de la celda gruesa "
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
     * La region encadenada (celdas con sus 8 hijas dentro) es EXACTAMENTE la rejilla del nivel fino.
     *
     * <p>Es lo que permite decir "donde el fino tiene dato, el grueso es su mipmap". Fuera de ahi no
     * hay hijas y la celda se resuelve con el gather + la costura del anillo. (o_-)</p>
     */
    @Test
    void laRegionEncadenadaEsExactamenteLaDelNivelFino() {
        int g = OrganelliumField.LADDER_GRID;
        int gy = OrganelliumField.LADDER_GRID_Y;
        for (int nivel = 1; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = lado(nivel);
            int fino = lado / 2;
            assertEquals(bloqueMin(fino, 0, 0), bloqueMin(lado, g / 4, 0),
                    "el borde bajo X de la region encadenada es el de la rejilla fina");
            assertEquals(bloqueMin(fino, g, 0), bloqueMin(lado, 3 * g / 4, 0),
                    "el borde alto X de la region encadenada es el de la rejilla fina");
            assertEquals(bloqueMin(fino, 0, 1), bloqueMin(lado, gy / 4, 1),
                    "el borde bajo Y de la region encadenada es el de la rejilla fina");
            assertEquals(bloqueMin(fino, gy, 1), bloqueMin(lado, 3 * gy / 4, 1),
                    "el borde alto Y de la region encadenada es el de la rejilla fina");
            assertTrue(hija0(g / 4 - 1, 0) < 0, "una celda antes ya se sale por abajo (nivel " + nivel + ")");
            assertTrue(hija0(3 * g / 4, 0) + 1 >= g,
                    "una celda despues ya se sale por arriba (nivel " + nivel + ")");
            assertTrue(hija0(gy / 4 - 1, 1) < 0, "c.y una antes ya se sale por abajo (nivel " + nivel + ")");
            assertTrue(hija0(3 * gy / 4, 1) + 1 >= gy,
                    "c.y una despues ya se sale por arriba (nivel " + nivel + ")");
        }
    }

    /**
     * LA ESCALA: el gather es un PROMEDIO DE VOLUMEN y no lleva `frac`.
     *
     * <p>`frac` = `(30/lado)^3` valia 1, 1, 0.82 y 0.10 segun el nivel: un salto de brillo POR NIVEL.
     * Mientras los niveles se calculaban por su cuenta eso "se compensaba" mal y el encadenado no
     * podia coincidir nunca con el gather. Ahora el promedio de los 8 sub-centros ES la correccion
     * (una fuente extensa conserva su valor; una puntual se reparte), la misma magnitud que el
     * promedio de las hijas. (x_x)</p>
     */
    @Test
    void elGatherEsUnPromedioDeVolumenYNoLlevaFrac() throws Exception {
        String kernel = leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");
        // OJO: se mira el CODIGO sin comentarios. Un gate que lee prosa se rompe con su propia
        // explicacion (el comentario de arriba NOMBRA `frac` justo para decir que se retiro). (x_x)
        String codigo = sinComentarios(kernel);
        assertFalse(codigo.contains("frac"),
                "`frac` cambia por nivel: es un salto de brillo garantizado. El promedio ya lo cubre");
        assertTrue(codigo.contains("int cuarto = lado / 4;"),
                "el gather tiene que evaluar la ley en los 8 centros de octante de la celda");
        assertTrue(codigo.contains("uint iF = uint(clamp(wAcum * 0.125, 0.0, 1.0) * 255.0 + 0.5);"),
                "y PROMEDIARLOS (1/8), no quedarse con uno");
        assertTrue(codigo.contains("2 * (c - ivec3(GRID / 2, GRID_Y / 2, GRID / 2))"),
                "la hija 0 tiene que usar la mitad de la rejilla (no literales atados a 32)");
        assertTrue(codigo.contains("int prevBase = int(pc.base) - CELLS;"),
                "el nivel anterior es el bloque contiguo de arriba en el atlas");
        assertTrue(codigo.contains("imageLoad(ladderImage"),
                "la cadena LEE las celdas del nivel anterior (interior heredado y borde del anillo)");
        assertTrue(codigo.contains("float t = clamp(1.0 - float(dk) / 4.0, 0.0, 1.0);"),
                "el anillo se cose con una rampa de 2 celdas gruesas (4 finas), no de golpe");
    }

    /**
     * EL MUESTREO: el fin de cada rejilla cae donde acaba su banda.
     *
     * <p>El nivel n llega a `128*nivelDelNivel - 64` bloques fuera de la caja, y su banda acaba en
     * `128<<n` de distancia a la caja. El `+64` del muestreo es exactamente el medio ancho de la caja:
     * si alguien lo cambia (o cambia la caja), queda una franja donde el nivel pesa y no tiene dato.
     * (o_O)</p>
     */
    @Test
    void laRejillaDeCadaNivelCubreSuBanda() throws Exception {
        int medioAnchoCaja = VoxelOccupancyBuffer.BOX_X * 16 / 2;
        for (int nivel = 0; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int alcanzaFuera = (OrganelliumField.LADDER_GRID / 2) * lado(nivel) - medioAnchoCaja;
            int finDeBanda = (128 << nivel) - medioAnchoCaja;
            // [DELTA] (2026-11-16) AHORA SE PIDE CUBRIR, NO IGUALAR: la rejilla se doblo (64x8x64) para
            // que la degradacion empiece MUY lejos, asi que cada nivel llega MAS alla de su banda. Lo
            // que sigue siendo obligatorio es que NUNCA se quede corto (si no, apaga luz que se usa).
            assertTrue(alcanzaFuera >= finDeBanda,
                    "el nivel " + nivel + " llega a " + alcanzaFuera + " y su banda acaba en "
                            + finDeBanda + ": devolveria cero dentro de su propia banda");
        }
        String include = leer("/assets/vulkanmod/shaders/include/organellium_field.glsl");
        assertTrue(include.contains("orgLadderDistancia(local) + " + medioAnchoCaja + ".0"),
                "el muestreo tiene que sumar el medio ancho de la caja (" + medioAnchoCaja
                        + ") para alinear rejilla y banda");
    }

    /**
     * EL PROMEDIO NO SUBE LA ENERGIA (la puerta contra el velo) y reparte la de una fuente puntual.
     *
     * <p>Espejo aritmetico: el valor de una celda nunca puede pasar del pico de la ley evaluada en su
     * centro, y con un emisor puntual el promedio de los 8 sub-centros es CLARAMENTE menor (eso es lo
     * que quita el "bloque uniforme", sin inventar ningun `frac`). (o_-)</p>
     */
    @Test
    void elPromedioNoSubeLaEnergiaYParteLaDeUnaFuentePuntual() {
        int[] lados = {8, 16, 32, 64};
        for (int lado : lados) {
            int cuarto = lado / 4;
            // Emisor de nivel 14 con la celda encima: pico en el centro, media en los sub-centros.
            float pico = CascadeGather.peso(14, 0);
            float suma = 0f;
            for (int j = 0; j < 8; j++) {
                int dx = ((j & 1) != 0) ? cuarto : -cuarto;
                int dy = (((j >> 1) & 1) != 0) ? cuarto : -cuarto;
                int dz = (((j >> 2) & 1) != 0) ? cuarto : -cuarto;
                suma += CascadeGather.peso(14, Math.max(Math.abs(dx), Math.max(Math.abs(dy), Math.abs(dz))));
            }
            float media = suma / 8f;
            assertTrue(media <= pico + 1e-6f,
                    "con lado " + lado + ": el promedio (" + media + ") no puede pasar el pico (" + pico + ")");
            assertTrue(media > 0f, "con lado " + lado + ": el promedio no puede ser cero");
            if (lado >= 32) {
                assertTrue(media < pico * 0.95f,
                        "con lado " + lado + ": una fuente puntual tiene que REPARTIRSE (media " + media
                                + " vs pico " + pico + "), o vuelve el bloque uniforme");
            }
        }
    }

    /**
     * LA COLUMNA DICE A QUE CHUNK PERTENECE (el sello).
     *
     * <p>El barrido se salta los chunks no cargados y deja la columna con los emisores del chunk que
     * ocupaba ese slot del anillo ANTES (65 chunks mas alla). Sin sello, el gather los coloca en la
     * posicion del chunk pedido: luz donde no hay nada. Con sello, la columna no aporta. (o_-)</p>
     */
    @Test
    void laColumnaDiceAQueChunkPertenece() throws Exception {
        assertTrue(LadderEmitters.sello(0, 0) != 0,
                "un chunk real nunca puede dar sello 0 (0 es 'columna vacia')");
        java.util.Set<Integer> vistos = new java.util.HashSet<>();
        for (int cz = -40; cz <= 40; cz += 7) {
            for (int cx = -40; cx <= 40; cx += 7) {
                assertTrue(vistos.add(LadderEmitters.sello(cx, cz)),
                        "dos chunks distintos no pueden compartir sello: (" + cx + "," + cz + ")");
            }
        }
        assertTrue(LadderEmitters.sello(0, 0) != LadderEmitters.sello(65, 0),
                "el chunk que comparte slot del anillo (65 mas alla) TIENE que dar otro sello");
        assertTrue(LadderEmitters.sello(-1, -1) != LadderEmitters.sello(-1, 0),
                "las coordenadas negativas tambien tienen que distinguirse");

        String codigo = sinComentarios(leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh"));
        assertTrue(codigo.contains("(cz & 0xFFFF) << 16)) + 1"),
                "el kernel tiene que calcular el sello con la MISMA formula que LadderEmitters.sello");
        assertTrue(codigo.contains("buckets[base + 1] != orgSelloCol(cx, cz)"),
                "el kernel tiene que comprobar el sello ANTES de leer los emisores");
        assertTrue(codigo.contains("uint p = buckets[base + 2 + i * 2];"),
                "los pares van despues del sello (stride 2 + 2K)");
        assertTrue(codigo.contains("uint color = buckets[base + 3 + i * 2];"),
                "y el color en la posicion siguiente");
    }

    /**
     * EL AURA LLEVA LA LUZ HASTA 256 BLOQUES, Y NO SE OCLUYE (por eso la aldea se lee encendida).
     *
     * <p>MEDIDO antes: la cola `(n/d)^2` daba 0,0012 a 100 bloques y el atlas guarda 8 bits => se
     * redondeaba a CERO. La luz lejana no se degradaba: NO EXISTIA mas alla de ~80 bloques.</p>
     *
     * <p>Y el aura NO pasa por la oclusion: las lamparas de una aldea estan DENTRO de las casas, asi que
     * la pared de su propia casa la bloqueaba y la aldea se veia apagada de noche (la hipotesis del
     * General). Un faro se ve de lejos aunque haya una pared.</p>
     */
    @Test
    void elAuraLlevaLaLuzHasta256BloquesYNoseOcluye() throws Exception {
        // Una antorcha (nivel 14): valores EN 8 BITS, que es lo que acaba en el atlas.
        float a100 = CascadeGather.aura(14, 100) * 255f;
        float a128 = CascadeGather.aura(14, 128) * 255f;
        float a200 = CascadeGather.aura(14, 200) * 255f;
        assertTrue(a100 >= 5f, "a 100 bloques tiene que quedar luz visible, no 0/255 (da " + a100 + ")");
        assertTrue(a128 >= 3f, "a 128 bloques tambien (da " + a128 + ")");
        assertTrue(a200 >= 1f, "a 200 bloques al menos 1/255 (da " + a200 + ")");
        assertTrue(CascadeGather.aura(14, 256) * 255f < 2f, "a 256 bloques se apaga");
        // La FISICA sin aura muere a 100 bloques: el aura es lo unico que queda ahi.
        assertTrue(CascadeGather.peso(14, 100) * 255f < 1f,
                "la ley fisica a 100 bloques es 0/255: si el aura no llega, no hay dato");
        // Monotona y escalada por nivel.
        float anterior = Float.MAX_VALUE;
        for (int d = 0; d <= 300; d++) {
            float w = CascadeGather.aura(14, d);
            assertTrue(w <= anterior + 1e-6f, "el aura tiene que ser monotona (d=" + d + ")");
            anterior = w;
        }
        assertTrue(CascadeGather.aura(15, 200) > CascadeGather.aura(2, 200),
                "el aura tiene que escalar con el nivel del emisor");

        // Los numeros viven en DOS sitios: kernel y modelo. Si divergen, la GPU y la CPU mienten.
        String codigo = sinComentarios(
                leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh"));
        assertTrue(codigo.contains("const float AURA = "
                        + String.format(java.util.Locale.ROOT, "%.2f", CascadeGather.AURA) + ";"),
                "AURA del kernel != CascadeGather.AURA");
        assertTrue(codigo.contains("const float ALCANCE_AURA = " + CascadeGather.ALCANCE + ";"),
                "ALCANCE_AURA del kernel != CascadeGather.ALCANCE");
        // LA ESTRUCTURA: la fisica se ocluye, el aura NO (son dos maximos separados).
        assertTrue(codigo.contains("if (iF > mejorF && !orgBloquea(ivec3(wx, wy, wz), objetivo))"),
                "la luz fisica tiene que pasar por la oclusion");
        assertTrue(codigo.contains("if (alAire) {"),
                "el aura tiene que exigir que el emisor este AL AIRE LIBRE (si no, la cueva inunda el bosque)");
        assertTrue(codigo.contains("uint iA = uint(clamp(orgAura(level, distCentro)"),
                "el aura se calcula APARTE y sin oclusion: es un faro, no luz fisica");
        assertTrue(codigo.contains("if (mejorA > mejorF)"),
                "el aura es un SUELO: entra con maximo, no se suma a la fisica");
        // Y la composicion: max, NO mix (el mix dejaba un hueco de 15 a 64 bloques).
        String include = sinComentarios(
                leer("/assets/vulkanmod/shaders/include/organellium_field.glsl"));
        assertTrue(include.contains("light = max(light, orgLadder(rel).rgb);"),
                "la escalera tiene que ser el SUELO de la luz (max), no otra capa que releva (mix)");
        assertFalse(include.contains("mix(orgLadder(rel).rgb, light, fade)"),
                "el mix caja/escalera dejaba un hueco de luz entre los 15 y los 64 bloques");
    }

    /**
     * LA CAPA LA ELIGE LA DISTANCIA DE DIBUJADO (no un numero hardcodeado).
     *
     * <p>La capa n cubre `+-128*2^n` bloques del centro de la caja, pero el muestreo empieza a mezclar
     * con la siguiente a MITAD de banda: si la ultima capa calculada cubriera justo el radio de dibujado,
     * el degradado a negro caeria dentro de la vista. Por eso se exige cubrir el DOBLE. Lo que no se
     * calcula se APAGA (cero), no se deja con luz vieja. (o_-)</p>
     */
    @Test
    void laCapaLaEligeLaDistanciaDeDibujado() {
        // Tabla del General: capas de calculo segun los chunks de dibujado.
        // (chunks, ultima capa = capas - 1)
        int[][] casos = {
            {8, 2},     // 3 capas
            {12, 3},    // 4 capas
            {16, 4},    // 5 capas
            {24, 4},    // 5 capas
            {32, 5},    // 6 capas
            {48, 5},    // 6 capas
        };
        for (int[] c : casos) {
            int capa = OrganelliumField.nivelParaRadio(c[0] * 16);
            assertEquals(c[1], capa, "con " + c[0] + " chunks tiene que elegirse la ultima capa " + c[1]);
            assertTrue(capa < OrganelliumField.LADDER_LEVELS, "y esa capa tiene que existir");
        }
        // La propiedad que importa: lo que se dibuja SIEMPRE cabe en la ultima capa calculada.
        for (int chunks = 2; chunks <= 64; chunks++) {
            int capa = OrganelliumField.nivelParaRadio(chunks * 16);
            int cubre = (OrganelliumField.LADDER_GRID / 2) * (8 << capa) - VoxelOccupancyBuffer.BOX_X * 8;
            assertTrue(cubre >= chunks * 16 - VoxelOccupancyBuffer.BOX_X * 8,
                    "con " + chunks + " chunks la capa " + capa + " cubre " + cubre + " bloques: no llega");
        }
        // Y el kernel tiene que respetar el modo apagado (si no, se queda luz vieja en ese hueco).
        String codigo;
        try {
            codigo = sinComentarios(
                    leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh"));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        assertTrue(codigo.contains("if (pc.copiar != 0u)"),
                "el kernel tiene que tener el modo APAGADO para las capas que no se calculan");
        assertTrue(codigo.contains("uvec4(0u, 0u, 0u, 255u)"),
                "y escribir cero (alfa 255: sin autoridad de near tier, como el resto de la escalera)");
    }

    /** Lee un recurso del classpath como ASCII. (o_-) */
    private static String leer(String path) throws Exception {
        try (java.io.InputStream in = LadderChainTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
    }

    /** El texto SIN comentarios de linea: un gate de texto tiene que mirar codigo, no prosa. (x_x) */
    private static String sinComentarios(String src) {
        StringBuilder out = new StringBuilder(src.length());
        for (String linea : src.split("\n", -1)) {
            int i = linea.indexOf("//");
            out.append(i >= 0 ? linea.substring(0, i) : linea).append('\n');
        }
        return out.toString();
    }
}
