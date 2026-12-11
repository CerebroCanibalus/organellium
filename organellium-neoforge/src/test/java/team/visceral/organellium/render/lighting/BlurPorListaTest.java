// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DEL DIFUMINADO POR LISTA.
//
// POR QUE EXISTE: el blur despachaba `(ATLAS_W / 64, ATLAS_H)` = 64 x 8.000 = 512.000 grupos por
// pasada, y corre DOS pasadas por frame. En regimen la mascara tiene OCHO tiles (`splatSecciones=8/8000`),
// o sea que 511.872 grupos de cada pasada no tenian nada que hacer y solo costaban lanzamiento. Con
// la caja de 24 el atlas crece a 13.824 filas: 1,77 millones de grupos por frame.
//
// Ahora el despacho es `(BLUR_TROZOS_POR_TILE, listaSucios)`. Eso ata tres cosas que pueden
// desalinearse EN SILENCIO (el shader compila igual y pinta menos):
//   1. el `local_size_x` del shader y el 64 de Java (`BLUR_GRUPO`);
//   2. la lista (binding 2) que sube `subirMascaraSucia` y la que lee el shader;
//   3. que el blur ya NO lea la mascara de bits (si volviera, el despacho por lista no la llenaria).
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class BlurPorListaTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path SHADER = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_blur/field_blur.csh");

    /**
     * **EL GRUPO DEL SHADER Y EL DE JAVA SON EL MISMO NUMERO.**
     *
     * <p>Si el shader declara 64 y Java despacha con 32, cada grupo del shader cae en la mitad de un
     * trozo y el kernel lee vecinos de otro sitio: el borde se ve raro y nadie sospecha del despacho.
     * (x_x)</p>
     */
    @Test
    void elGrupoDelShaderYElDeJavaSonElMismoNumero() throws Exception {
        String shader = leer(SHADER);
        Matcher m = Pattern.compile("local_size_x\\s*=\\s*(\\d+)").matcher(shader);
        assertTrue(m.find(), "el shader del blur tiene que declarar `local_size_x`");
        int grupoShader = Integer.parseInt(m.group(1));

        String java = leer(CAMPO);
        Matcher j = Pattern.compile("BLUR_GRUPO\\s*=\\s*(\\d+)").matcher(java);
        assertTrue(j.find(), "falta `BLUR_GRUPO` en Java (el ancho de grupo con el que se despacha)");
        assertEquals(grupoShader, Integer.parseInt(j.group(1)),
                "el ancho de grupo de Java y el `local_size_x` del shader tienen que ser el mismo");
    }

    /**
     * **EL SHADER LEE LA LISTA, NO LA MASCARA DE BITS.**
     *
     * <p>Y el despacho cubre los trozos de UN tile por fila de la lista: si el shader volviera a
     * deducir el tile de `gl_GlobalInvocationID`, el despacho por lista le daria coordenadas que no
     * son las de los tiles sucios. (o_-)</p>
     */
    @Test
    void elShaderLeeLaListaYNoLaMascara() throws Exception {
        String shader = leer(SHADER);
        assertTrue(shader.contains("binding = 2) readonly buffer TilesSucios"),
                "el binding 2 del blur tiene que ser la LISTA (`TilesSucios`)");
        assertTrue(shader.contains("tiles[pc.base + gl_WorkGroupID.y]"),
                "el tile sale de la lista, indexado por `gl_WorkGroupID.y` mas la base de la ola");
        // Sin comentarios: el arreglo se EXPlICA citando la mascara vieja (landmine 239).
        assertFalse(sinComentarios(shader).contains("sucios["),
                "el shader volvio a leer la mascara de bits: el despacho por lista no la llena");
    }

    /**
     * **EL DESPACHO ES (TROZOS DE UN TILE, TILES DE LA OLA) EN LAS DOS PASADAS, Y LA OLA CABE EN EL
     * TEMPORAL.**
     *
     * <p>Y el blur coge la LISTA, no la mascara: si bindeara `dirtyMaskBuffer` (que sigue existiendo
     * para el splat), el shader leeria la mascara como si fuera una lista de tiles y difuminaria
     * tiles al azar. Las dos pasadas llevan el mismo despacho: si una se quedara con el viejo, la
     * mitad del atlas se difuminaria dos veces y la otra ninguna.</p>
     *
     * <p>[DELTA] MEMORIA (2026-12-10): el temporal es una ola, no el atlas. Si `BLUR_FRANJA_TILES`
     * y el alto del temporal se separan, el shader escribe FUERA de la imagen (o el temporal vuelve
     * a crecer sin que nadie lo vea). Las tres cosas se atan aqui. (x_x)</p>
     */
    @Test
    void elDespachoEsPorListaEnLasDosPasadas() throws Exception {
        String java = leer(CAMPO);
        String blur = entre(java, "private static void blur(", "P1 LUMINA-P (2026-11-17, noche 12)");

        assertEquals(2, contar(blur, "dispatch(cb, BLUR_TROZOS_POR_TILE, n, 1)"),
                "las DOS pasadas (horizontal y vertical) despachan por lista");
        assertEquals(2, contar(blur, "dirtyListBuffer.getId()"),
                "las dos pasadas bindean la LISTA");
        assertFalse(blur.contains("dirtyMaskBuffer.getId()"),
                "el blur no puede bindear la mascara del splat: la leeria como lista de tiles");
        assertTrue(java.contains("BLUR_TROZOS_POR_TILE = (TILE_W / BLUR_GRUPO) * TILE_H"),
                "los grupos de un tile son (TILE_W / grupo) * TILE_H");
        // La ola: el bucle, el tamano del temporal y lo que se empuja al shader.
        assertTrue(blur.contains("base += BLUR_FRANJA_TILES"),
                "el blur tiene que ir POR OLAS de BLUR_FRANJA_TILES tiles");
        assertEquals(2, contar(blur, "BLUR_PUSH.putInt(base)"),
                "las dos pasadas tienen que empujar la base de la ola");
        assertTrue(java.contains("VulkanImage.builder(TILE_W, BLUR_FRANJA_TILES * TILE_H)"),
                "el temporal es una ola (BLUR_FRANJA_TILES tiles de TILE_H filas)");
    }

    /** El codigo sin comentarios de linea (para no confundir una cita con codigo). (o_-) */
    private static String sinComentarios(String src) {
        StringBuilder sb = new StringBuilder();
        for (String linea : src.split("\n")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    private static int contar(String texto, String aguja) {        int n = 0;
        int i = 0;
        while ((i = texto.indexOf(aguja, i)) >= 0) {
            n++;
            i += aguja.length();
        }
        return n;
    }

    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        assertTrue(a >= 0, "no encuentro `" + desde + "`");
        int b = src.indexOf(hasta, a + desde.length());
        return b < 0 ? src.substring(a) : src.substring(a, b);
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
