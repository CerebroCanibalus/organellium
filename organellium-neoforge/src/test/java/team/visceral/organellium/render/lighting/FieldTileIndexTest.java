// [DELTA] (2026-11-14) EL GATE DEL INDICE DEL TILE DEL CAMPO (una sola formula en cuatro sitios).
//
// POR QUE EXISTE (el bug medido el 2026-11-14): la rejilla del campo paso de 8 a 16 muestras por eje
// y `field_bake.csh` se quedo con `ly * 8 + lx` mientras el vertex (`organellium_field.glsl`), el
// splat de la luz dinamica (`field_splat.csh`) y la subida del cache (`field_upload.csh`) usaban
// `ly * LATTICE + lx`. El sintoma no fue "un poco de ruido": el horneado escribia en OTRA muestra
// (permutacion por altura) y para ly >= 9 en columnas que nadie leia => la luz de BLOQUE salia
// corrida y con manchas negras, mientras la DINAMICA (que si usaba LATTICE) se veia perfecta.
//
// Es la misma familia de las landmines 106 (dispatch hardcodeado) y 107 (dos indexaciones de la misma
// rejilla): una constante que cambia y un sitio que se queda atras, sin error de compilacion y sin
// gate de comportamiento posible (hace falta GPU).
//
// El gate es TEXTUAL a proposito: comprueba que los cuatro sitios contienen la MISMA expresion, y que
// ninguno tiene un multiplicador LITERAL (un `* 8` o un `* 16` hardcodeado). (o_O)

package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class FieldTileIndexTest {

    private static final String BAKE = "/assets/vulkanmod/shaders/basic/field_bake/field_bake.csh";
    private static final String SPLAT = "/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh";
    private static final String UPLOAD = "/assets/vulkanmod/shaders/basic/field_upload/field_upload.csh";
    private static final String READ = "/assets/vulkanmod/shaders/include/organellium_field.glsl";
    private static final String ATLAS = "/assets/vulkanmod/shaders/include/organellium_atlas.glsl";

    /**
     * LOS CUATRO SITIOS QUE ESCRIBEN O LEEN EL TILE usan LA MISMA formula.
     *
     * <p>Si uno solo se queda atras, la luz de bloque se lee de otra muestra y el defecto es
     * invisible para los tests de comportamiento (hace falta GPU). Este gate lo caza en el texto.
     * (x_x)</p>
     */
    @Test
    void losCuatroSitiosDelTileUsanLaMismaFormula() throws Exception {
        // El horneado, el splat y la subida trabajan con los NOMBRES locales del compute.
        for (String shader : List.of(BAKE, SPLAT, UPLOAD)) {
            String src = leer(shader);
            assertEquals(1, contar(src, "TILE_W +"),
                    shader + ": tiene que haber UNA sola linea de texel (si hay mas, hay una copia suelta)");
            assertTrue(src.contains("ly * LATTICE + lx"),
                    shader + ": el texel tiene que ser `ly * LATTICE + lx` (no un 8 hardcodeado)");
        }

        // El vertex usa los nombres del include de LECTURA (ls = indice dentro de la seccion).
        String read = leer(READ);
        // [DELTA] LUMINA PERF (2026-12-21): ahora hay DOS consumidores en el include de lectura: el
        // camino de 8 taps (`fieldSample`) y el de 1 texel del atlas de ESQUINAS (`orgCampoTerreno`).
        // Los dos tienen que usar la MISMA formula. (o_-)
        assertEquals(2, contar(read, "TILE_W +"),
                READ + ": tienen que ser las DOS lineas de texel (8 taps y esquina)");
        for (String linea : read.split("\n")) {
            if (linea.contains("TILE_W +")) {
                assertTrue(linea.contains("ls.y * FIELD_LATTICE + ls.x"),
                        READ + ": el texel tiene que ser `ls.y * FIELD_LATTICE + ls.x`: " + linea.trim());
            }
        }
    }

    /**
     * NINGUN MULTIPLICADOR LITERAL EN LA LINEA DEL TEXEL.
     *
     * <p>Es el corazon del gate: `ly * 8 + lx` sigue siendo sintacticamente valido y sigue
     * compilando. Lo unico que lo distingue es que el factor es un NUMERO en vez de la constante.
     * Se recorren las cuatro fuentes y se prohIbe `* <digitos>` en cualquier linea que hable del
     * tile. (o_-)</p>
     */
    @Test
    void ningunaLineaDelTexelTieneUnMultiplicadorLiteral() throws Exception {
        Pattern literal = Pattern.compile("\\*\\s*\\d");
        List<String> malas = new ArrayList<>();

        for (String shader : List.of(BAKE, SPLAT, UPLOAD, READ)) {
            for (String linea : leer(shader).split("\n")) {
                if (!linea.contains("TILE_W +")) {
                    continue;
                }
                Matcher m = literal.matcher(linea);
                if (m.find()) {
                    malas.add(shader + ": " + linea.trim());
                }
            }
        }

        assertTrue(malas.isEmpty(), "texel con multiplicador literal (usa la constante): " + malas);
    }

    /**
     * LAS CONSTANTES DE LOS DOS LADOS DICEN LO MISMO (Java, el compute y el vertex).
     *
     * <p>Es el mismo ancla que la landmine 106 pide para los `dispatch(...)`: una constante de tamano
     * con dos o tres espejos necesita que alguien los compare en el build, no en una captura.
     * (⌒‿⌒)</p>
     */
    @Test
    void laRejillaDiceLoMismoEnJavaYEnLosDosIncludes() throws Exception {
        int java = OrganelliumField.LATTICE;

        assertEquals(java, entero(leer(ATLAS), "const int LATTICE = (\\d+);"), "atlas.glsl (compute)");
        assertEquals(java, entero(leer(READ), "const int FIELD_LATTICE = (\\d+);"), "field.glsl (vertex)");

        // Y el tile: LATTICE^2 columnas por LATTICE filas (la formula, no un numero suelto).
        assertEquals(java * java, OrganelliumField.TILE_W, "Java: TILE_W = LATTICE^2");
        assertEquals(java, OrganelliumField.TILE_H, "Java: TILE_H = LATTICE");
        assertEquals(16 / java, OrganelliumField.SAMPLE_STEP, "Java: SAMPLE_STEP = 16 / LATTICE");

        // [DELTA] S1-bis (2026-12-15): el AGRUPADO del layout tambien tiene espejo Java/GLSL.
        String layout = leer("/assets/vulkanmod/shaders/include/organellium_layout.glsl");
        assertEquals(OrganelliumField.ORG_TILES_POR_PAGINA,
                entero(layout, "const int ORG_TILES_POR_PAGINA = (\\d+);"), "layout.glsl (agrupado)");
    }

    /**
     * [DELTA] S1-bis (2026-12-15): EL LAYOUT AGRUPADO CABE EN EL ATLAS.
     *
     * <p>`ATLAS_H` se redondea a filas de pagina enteras justo para esto: con la altura vieja
     * (8000) los cuatro ultimos slots escribian fuera de la imagen y se quedaban sin luz SIN
     * ningun error. Este gate recorre los 8000 slots. (x_x)</p>
     */
    @Test
    void elLayoutAgrupadoCabeEnElAtlas() {
        for (int slot = 0; slot < OrganelliumField.SLOTS; slot++) {
            int tx = OrganelliumField.tileX(slot);
            int ty = OrganelliumField.tileY(slot);
            assertTrue(tx >= 0 && tx < OrganelliumField.TILES_PER_ROW,
                    "slot " + slot + " con tileX=" + tx);
            assertTrue((ty + 1) * OrganelliumField.TILE_H <= OrganelliumField.ATLAS_H,
                    "slot " + slot + " escribe fuera del atlas: fila de tile " + ty);
        }
    }

    /** Una linea normalizada (sin CR) para que el gate no dependa del fin de linea. (o_-) */
    private static String leer(String path) throws Exception {
        try (InputStream in = FieldTileIndexTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("\r", "");
        }
    }

    private static int contar(String src, String que) {
        int n = 0;
        for (String linea : src.split("\n")) {
            if (linea.contains(que)) {
                n++;
            }
        }
        return n;
    }

    private static int entero(String src, String regex) {
        Matcher m = Pattern.compile(regex).matcher(src);
        assertTrue(m.find(), "no encuentro la constante: " + regex);
        return Integer.parseInt(m.group(1));
    }
}