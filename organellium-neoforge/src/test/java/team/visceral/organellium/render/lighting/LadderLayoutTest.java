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
     * [DELTA] (2026-11-16) EL PUSH CONSTANT DE LA ESCALERA: JAVA Y EL SHADER DICEN EL MISMO NUMERO.
     *
     * <p>El kernel `field_ladder.csh` declara `layout(push_constant) LadderPush { uint ...; }`. Si
     * Java escribe 8 uints y el shader declara 7 (o al reves), el push se lee CORRIDO: el shader lee
     * `reach` del sitio de otro campo. Ancla contra la deriva, como el gate del indice.</p>
     */
    @Test
    void elPushConstantDeLaEscaleraCoincideConJava() throws Exception {
        String kernel = leer("/assets/vulkanmod/shaders/basic/field_ladder/field_ladder.csh");
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("uniform LadderPush \\{(.*?)\\} pc;", java.util.regex.Pattern.DOTALL)
                .matcher(kernel);
        assertTrue(m.find(), "el kernel tiene que declarar el bloque LadderPush");
        String cuerpo = m.group(1);
        int uints = 0;
        java.util.regex.Matcher u = java.util.regex.Pattern.compile("\\buint\\s+\\w+;").matcher(cuerpo);
        while (u.find()) {
            uints++;
        }
        assertEquals(OrganelliumField.LADDER_PUSH_UINTS, uints,
                "el bloque LadderPush del shader tiene que tener LADDER_PUSH_UINTS uints (=8)");
        assertTrue(cuerpo.contains("uint reach;"),
                "el push de la escalera tiene que llevar el campo `reach` (el corte de distancia)");
    }

    /** Lee un recurso del classpath como ASCII. (o_-) */
    private static String leer(String path) throws Exception {
        try (java.io.InputStream in = LadderLayoutTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.US_ASCII);
        }
    }
}