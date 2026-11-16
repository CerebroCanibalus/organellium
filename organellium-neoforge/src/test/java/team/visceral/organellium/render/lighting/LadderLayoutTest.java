// [DELTA] (2026-11-14) - Module: neoforge
//
// EL GATE DE LA ESCALERA POR PROFUNDIDAD: sus reservas en el atlas y su GRADIENTE EN PANTALLA.
//
// POR QUE EXISTE: la escalera vive en las filas de abajo del atlas del campo (mismo `Sampler6`, cero
// descriptores nuevos). Si `LADDER_BASE` se equivoca, el kernel de la escalera ESCRIBE ENCIMA de los
// tiles del near tier y la luz de todo el juego sale corrida: un sintoma que no dice nada de la
// causa. Y si el lado de la celda no sigue a la profundidad, la degradacion vuelve a ser un anillo.
//
// LAS DOS PROPIEDADES QUE FIJA:
//  1. La escalera NO se solapa con el campo (ni con la fila de abajo).
//  2. El lado de la celda de cada nivel da entre 48 y 96 px en el borde ALTO de su banda de
//     profundidad (la propiedad que hace "natural" la degradacion: el detalle en pantalla es
//     constante). Con el focal de 1080p y FOV 70 (771 px).
//
// ASCII puro. (⌒‿⌒)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class LadderLayoutTest {

    /** 1080p a FOV 70: los pixeles por bloque a 1 bloque de distancia. */
    private static final double FOCAL = 771.0;

    /**
     * [DELTA] (2026-11-14) LA ESCALERA EMPIEZA DONDE ACABA EL CAMPO Y CABE EN LAS FILAS EXTRA.
     *
     * <p>Es el invariante que evita el peor fallo posible (el kernel de la escalera escribiendo en
     * los tiles del near tier). (o_O)</p>
     */
    @Test
    void laEscaleraNoSeSolapaConElCampoYCabe() {
        assertEquals(OrganelliumField.ATLAS_H * OrganelliumField.ATLAS_W, OrganelliumField.LADDER_BASE,
                "la escalera empieza justo debajo de la ultima fila del campo");

        int fin = OrganelliumField.LADDER_BASE + OrganelliumField.LADDER_TEXELS;
        int capacidad = OrganelliumField.ATLAS_H_TOTAL * OrganelliumField.ATLAS_W;

        assertTrue(fin <= capacidad,
                "la escalera (" + fin + ") no cabe en el atlas (" + capacidad + ")");
        assertTrue(OrganelliumField.LADDER_TEXELS <= OrganelliumField.LADDER_ROWS * OrganelliumField.ATLAS_W,
                "las filas reservadas tienen que cubrir los texeles de la escalera");
        assertTrue(OrganelliumField.ATLAS_H_TOTAL >= OrganelliumField.ATLAS_H,
                "el atlas crece, nunca mengua");
    }

    /**
     * [DELTA] (2026-11-14) LA PROPIEDAD DE DISENO: EL DETALLE EN PANTALLA ES CONSTANTE.
     *
     * <p>Con el nivel L cubriendo las profundidades `[64*2^L, 128*2^L)`, una celda de `8*2^L`
     * bloques mide entre 96 y 48 px en TODO ese rango. Si un cambio de constantes rompe eso, la
     * degradacion vuelve a ser visible por bandas (o se tira detalle).</p>
     *
     * <p>[DELTA] (2026-11-14, tarde) ESTA ES LA PUERTA DEL "SE DEGRADA DEMASIADO PRONTO": con tres
     * niveles (16/32/64) la banda 64-128 usaba celdas de 16 => 193 px, el DOBLE de la ley, y el
     * escalon caia justo donde el ojo mira. Ahora son cuatro niveles y cada banda mide 96..48 px.</p>
     */
    @Test
    void elDetalleEnPantallaEsConstanteEnCadaBanda() {
        for (int nivel = 0; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = 8 << nivel;
            double cerca = 64.0 * (1 << nivel);
            double lejos = 128.0 * (1 << nivel);

            double pxLejos = FOCAL * lado / lejos;    // el borde ALTO de la banda (el peor caso)
            double pxCerca = FOCAL * lado / cerca;

            assertTrue(pxLejos >= 40.0 && pxLejos <= 110.0,
                    "nivel " + nivel + ": " + String.format("%.1f", pxLejos) + " px en el borde lejano");
            assertTrue(pxCerca <= 2.0 * pxLejos + 1.0, "nivel " + nivel + ": el rango no puede doblarse");
        }
    }

    /**
     * [DELTA] (2026-11-14) LA REJILLA CUBRE LA PANTALLA EN EL BORDE DE SU BANDA.
     *
     * <p>Ahi esta el defecto que el General reporto: si la rejilla de un nivel no cubre el ancho de
     * la pantalla en su profundidad maxima, las ESQUINAS de esa banda se quedan sin luz. Se exige el
     * ancho con FOV 70 (media pantalla = 0.7 * profundidad). (x_x)</p>
     */
    @Test
    void laRejillaCubreLaPantallaEnElBordeDeSuBanda() {
        double tan35 = Math.tan(Math.toRadians(35.0));

        for (int nivel = 0; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = 8 << nivel;
            double mitadRejilla = 0.5 * OrganelliumField.LADDER_GRID * lado;
            double mitadPantalla = tan35 * 128.0 * (1 << nivel);

            assertTrue(mitadRejilla >= mitadPantalla,
                    "nivel " + nivel + ": la rejilla cubre " + mitadRejilla + " y la pantalla pide "
                            + mitadPantalla);
        }
    }

    /**
     * [DELTA] (2026-11-14, tarde) EL ATLAS TIENE QUE TENER TANTAS FILAS COMO DICE EL SHADER.
     *
     * <p>Si Java dimensiona la imagen con una cuenta y el include cree otra, la escalera escribe o
     * lee fuera de su region: o pisa los tiles del campo (luz corrida en todo el juego) o el nivel
     * nuevo sale negro. Es ancla de texto contra la deriva, como el gate del indice.</p>
     */
    @Test
    void lasFilasDeLaEscaleraCoincidenConElShader() throws Exception {
        String include = leer("/assets/vulkanmod/shaders/include/organellium_field.glsl");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("const int LADDER_ROWS = (\\d+);").matcher(include);
        assertTrue(m.find(), "el include tiene que declarar LADDER_ROWS");
        assertEquals(OrganelliumField.LADDER_ROWS, Integer.parseInt(m.group(1)),
                "LADDER_ROWS de Java y del shader tienen que ser el mismo numero");
    }

    /**
     * [DELTA] (2026-11-14) EL INDICE DE LA CELDA ES EL MISMO EN EL KERNEL Y EN EL MUESTREO.
     *
     * <p>El kernel escribe en `id` con el decode `x = id % 32, y = (id/32) % 8, z = id/256`, o sea
     * `id = x + 32*y + 256*z`. El muestreo tiene que usar ESA formula (y no `((y*32)+z)*32+x`, que es
     * otra permutacion): con dos, el muestreo lee OTRA celda y la escalera parece vacia aunque el
     * kernel escriba bien. MEDIDO el 2026-11-14: `n=512, pasadas=21` y ni un pixel de luz a 90
     * bloques; la causa era exactamente esta. (x_x)</p>
     *
     * <p>Se comprueba contra el TEXTO del include y del compute (como hace `VoxelOcclusionTest` con la
     * regla de la esquina): no es una comprobacion de comportamiento, es un ancla contra la deriva.
     * (o_-)</p>
     */
    @Test
    void elIndiceDeLaCeldaEsElMismoQueElDelKernel() throws Exception {
        java.util.Set<Integer> vistos = new java.util.HashSet<>();

        for (int z = 0; z < 32; z++) {
            for (int y = 0; y < 8; y++) {
                for (int x = 0; x < 32; x++) {
                    int id = x + 32 * y + 32 * 8 * z;

                    assertTrue(id >= 0 && id < 8192, "el indice tiene que caer en la rejilla");
                    assertTrue(vistos.add(id), "el indice tiene que ser biyectivo (repetido: " + id + ")");
                }
            }
        }

        String include = leer("/assets/vulkanmod/shaders/include/organellium_field.glsl");
        String kernel = leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");

        assertTrue(include.contains("c.x + LADDER_GRID * c.y + LADDER_GRID * LADDER_GRID_Y * c.z"),
                "el muestreo tiene que indexar x + 32*y + 256*z");
        assertTrue(kernel.contains("ivec3(id % GRID, (id / GRID) % GRID_Y, id / (GRID * GRID_Y))"),
                "el kernel tiene que decodificar x = id%32, y = (id/32)%8, z = id/256");
    }

    /**
     * [DELTA] (2026-11-16) EL BUCKET POR COLUMNA: Java Y EL SHADER DICEN LOS MISMOS NUMEROS.
     *
     * <p>El kernel lee `buckets[]` con `BUCK_STRIDE` etc. Si Java escribe con un layout y el shader lee
     * con otro, la luz lejana sale corrida o en negro. Ancla contra la deriva (como el gate del indice).</p>
     */
    @Test
    void lasConstantesDelBucketCoincidenConElShader() throws Exception {
        String kernel = leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");
        assertTrue(kernel.contains("const int BUCK_K = " + LadderEmitters.BUCK_K + ";"),
                "BUCK_K del shader != LadderEmitters.BUCK_K");
        assertTrue(kernel.contains("const int BUCK_STRIDE = " + LadderEmitters.BUCK_STRIDE + ";"),
                "BUCK_STRIDE del shader != LadderEmitters.BUCK_STRIDE");
        assertTrue(kernel.contains("const int BUCK_PASO = " + LadderEmitters.PASO + ";"),
                "BUCK_PASO del shader != LadderEmitters.PASO");
        assertTrue(kernel.contains("const int BUCK_YBIAS = " + LadderEmitters.Y_BIAS + ";"),
                "BUCK_YBIAS del shader != LadderEmitters.Y_BIAS");
        assertTrue(kernel.contains("buffer EmitterBuckets"),
                "el kernel tiene que declarar el buffer EmitterBuckets");
    }

    /**
     * [DELTA] (2026-11-16) LA REJILLA DE CADA NIVEL CUBRE SU BANDA (la puerta del anclaje al MUNDO).
     *
     * <p>Desde la Fase 4.1 el nivel se elige por la distancia de la muestra A LA CAJA: el nivel L
     * manda en la cascara `[64*2^L, 128*2^L)` bloques fuera de la caja. Para que eso no devuelva CERO
     * en la mitad de su banda, su rejilla (32x8x32 celdas de `8*2^L`) tiene que llegar al menos hasta
     * donde empieza a mandar: `16*(8*2^L)` desde el CENTRO de la caja, o sea `16*(8*2^L) - 64` bloques
     * FUERA de la caja en X/Z.</p>
     *
     * <p>Si alguien cambia el numero de celdas (32) o el lado (8), esta puerta lo caza: el sintoma
     * seria luz que se apaga en anillos, que se diagnostica fatal. (o_-)</p>
     */
    @Test
    void laRejillaDeCadaNivelCubreSuBanda() {
        int mitadCajaXZ = VoxelOccupancyBuffer.BOX_X * 16 / 2;      // 64 bloques
        int mitadCajaY = VoxelOccupancyBuffer.BOX_Y * 16 / 2;       // 32 bloques
        for (int nivel = 0; nivel < OrganelliumField.LADDER_LEVELS; nivel++) {
            int lado = 8 << nivel;
            int alcanceXZ = (OrganelliumField.LADDER_GRID / 2) * lado - mitadCajaXZ;
            int alcanceY = (OrganelliumField.LADDER_GRID_Y / 2) * lado - mitadCajaY;
            int banda = 64 << nivel;                                 // donde el nivel empieza a mandar
            assertTrue(alcanceXZ >= banda,
                    "el nivel " + nivel + " llega a " + alcanceXZ + " bloques fuera de la caja en X/Z "
                            + "y su banda empieza en " + banda + ": devolveria cero en su propia banda");
            // La Y de la rejilla es mas corta a proposito (8 celdas): lo que se exige es que CUBRA la
            // caja en vertical, no que llegue lejos. El hueco vertical fino queda declarado en
            // `orgLadder` (fuera de esto: otro frente).
            assertTrue(alcanceY >= 0,
                    "el nivel " + nivel + " tiene que cubrir la caja en Y (alcance " + alcanceY + ")");
        }
    }

    /**
     * [DELTA] (2026-11-16) LA LUZ NO PUEDE DEPENDER DE HACIA DONDE MIRES.
     *
     * <p>El nivel de la escalera lo decidia `prof` (la profundidad de VISTA, `gl_Position.w`): el
     * mismo punto del mundo cambiaba de nivel al girar, el nivel grueso promediaba el foco y lo
     * borraba. Reportado: "una charca de lava ilumina y la otra no, y depende de hacia donde mire".</p>
     *
     * <p>Esta puerta impide que vuelva: la escalera se decide por `orgLadderDistancia` (una funcion
     * del MUNDO) y ninguna llamada del terreno pasa `gl_Position.w`. (o_-)</p>
     */
    @Test
    void laLuzNoDependeDeHaciaDondeMires() throws Exception {
        String include = leer("/assets/vulkanmod/shaders/include/organellium_field.glsl");
        assertTrue(include.contains("float orgLadderDistancia(vec3 rel)"),
                "falta `orgLadderDistancia`: el nivel tiene que anclarse al mundo");
        assertTrue(include.contains("vec4 orgLadder(vec3 local)"),
                "`orgLadder` ya no lleva profundidad de vista");
        assertTrue(include.contains("float d = max(orgLadderDistancia(local) + 64.0, 1.0);"),
                "la distancia que decide el nivel tiene que ser la de la CAJA (mundo) + su medio ancho, "
                        + "no la camara");
        for (String vsh : new String[]{"/assets/vulkanmod/shaders/basic/terrain/terrain.vsh",
                "/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh"}) {
            String src = leer(vsh);
            assertFalse(src.contains("orgFieldMask(preWavePos, gl_Position.w)")
                            || src.contains("orgFieldMaskTerreno(preWavePos, gl_Position.w)"),
                    vsh + " vuelve a pasar la profundidad de vista: la luz mudaria al girar");
            assertTrue(src.contains("orgFieldMaskTerreno(preWavePos)"),
                    vsh + " tiene que usar el camino del terreno (caja + escalera)");
        }
    }

    /** Lee un recurso del classpath como ASCII. (o_-) */
    private static String leer(String path) throws Exception {
        try (java.io.InputStream in = LadderLayoutTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
    }
}