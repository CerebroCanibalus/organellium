// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DE LA CAJA: UN SOLO NUMERO, EN UN SOLO SITIO.
//
// POR QUE EXISTE: el tamano de la caja estaba escrito a mano en el include GLSL (`const int BOX_X =
// 20`) y en Java (`VoxelOccupancyBuffer.BOX_X`). Dos espejos del mismo numero: el dia que se cambia
// uno, el otro se queda con el viejo y la luz cae en la seccion equivocada. Compila, corre y dibuja
// otra cosa (landmines 106/111). Hoy el shader ya no lleva el numero: recibe `ORG_CAJA_X` como define.
//
// ESTA PUERTA VIGILA TRES COSAS:
//   1. el include NO tiene el literal, deriva de `ORG_CAJA_X` (y el `#ifndef` de reserva existe);
//   2. el valor de RESERVA coincide con `VoxelOccupancyBuffer`, porque una compilacion que no pase por
//      el motor (los tests de SPIR-V, un camino nuevo) usaria el de reserva y serian DOS verdades;
//   3. `definesDeCaja()` publica los tres ejes con los numeros de Java.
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

class CajaInyectadaTest {

    private static final Path ATLAS = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_atlas.glsl");
    private static final Path CAMPO = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_field.glsl");

    /**
     * **EL INCLUDE NO TIENE EL NUMERO: DERIVA DEL DEFINE.**
     *
     * <p>Y el `#ifndef` de reserva tiene que estar: sin el, cualquier compilacion que no pase por el
     * motor (los tests de SPIR-V compilan el fuente tal cual, sin defines) fallaria con "ORG_CAJA_X
     * undeclared identifier" y el arreglo romperia la verificacion offline. (o_-)</p>
     */
    @Test
    void elIncludeDerivaLaCajaDelDefine() throws Exception {
        String src = leer(ATLAS);
        for (String eje : new String[]{"X", "Y", "Z"}) {
            assertTrue(src.contains("#ifndef ORG_CAJA_" + eje),
                    "falta el `#ifndef ORG_CAJA_" + eje + "` de reserva");
            assertTrue(src.contains("const int BOX_" + eje + " = ORG_CAJA_" + eje + ";"),
                    "BOX_" + eje + " tiene que derivar de ORG_CAJA_" + eje + ", no de un numero");
        }
        // OJO: sin comentarios. Un comentario que CITA el codigo viejo (`era const int BOX_X = 20`) no
        // es codigo cableado, y contarlo pone el gate rojo por el TEXTO (landmine 239).
        assertFalse(Pattern.compile("const int BOX_[XYZ] = \\d+;").matcher(sinComentarios(src)).find(),
                "queda un `const int BOX_? = <numero>` cableado: ese es el espejo que se queda atras");
    }

    /** El fuente sin los comentarios de linea (para no confundir un ejemplo citado con codigo). */
    private static String sinComentarios(String src) {
        StringBuilder sb = new StringBuilder();
        for (String linea : src.split("\n")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    /**
     * **LA RESERVA DEL SHADER ES EL MISMO NUMERO QUE JAVA.**
     *
     * <p>Si el `#ifndef` dice 20 y `VoxelOccupancyBuffer.BOX_X` dice 24, las compilaciones sin define
     * (los tests, y cualquier camino futuro que no instale el prefijo) hornean con una caja y Java
     * indexa con otra: exactamente el fallo que este trabajo quita. (x_x)</p>
     */
    @Test
    void elValorDeReservaCoincideConJava() throws Exception {
        String src = leer(ATLAS);
        assertEquals(VoxelOccupancyBuffer.BOX_X, reserva(src, "X"), "ORG_CAJA_X de reserva contra BOX_X");
        assertEquals(VoxelOccupancyBuffer.BOX_Y, reserva(src, "Y"), "ORG_CAJA_Y de reserva contra BOX_Y");
        assertEquals(VoxelOccupancyBuffer.BOX_Z, reserva(src, "Z"), "ORG_CAJA_Z de reserva contra BOX_Z");
        assertEquals(VoxelOccupancyBuffer.SLOTS,
                VoxelOccupancyBuffer.BOX_X * VoxelOccupancyBuffer.BOX_Y * VoxelOccupancyBuffer.BOX_Z,
                "SLOTS tiene que ser el producto de los tres ejes");
    }

    /**
     * **LOS DOS JUEGOS DE CONSTANTES SON EL MISMO DEFINE** (el atlas y el terreno).
     *
     * <p>El atlas declara `BOX_*` y el terreno `ORG_BOX_*`: dos nombres para el mismo numero. Ya se
     * pago una vez (S5-L128: se subio `BOX_Y` 4->16, el terreno se quedo en 4 y la luz salia de otra
     * seccion; el sintoma fue R=0 por encima de y=64). Ahora los dos derivan de `ORG_CAJA_*`: no hay
     * dos numeros que puedan discrepar. (^_^)</p>
     */
    @Test
    void elTerrenoUsaElMismoDefineQueElAtlas() throws Exception {
        String campo = leer(CAMPO);
        for (String eje : new String[]{"X", "Y", "Z"}) {
            assertTrue(campo.contains("#ifndef ORG_CAJA_" + eje),
                    "el terreno no tiene el `#ifndef ORG_CAJA_" + eje + "` de reserva");
            assertTrue(campo.contains("const int ORG_BOX_" + eje + " = ORG_CAJA_" + eje + ";"),
                    "ORG_BOX_" + eje + " del terreno tiene que ser un ALIAS del define, no un numero");
        }
        assertEquals(VoxelOccupancyBuffer.BOX_X, reserva(campo, "X"), "reserva del terreno contra BOX_X");
        assertEquals(VoxelOccupancyBuffer.BOX_Y, reserva(campo, "Y"), "reserva del terreno contra BOX_Y");
        assertEquals(VoxelOccupancyBuffer.BOX_Z, reserva(campo, "Z"), "reserva del terreno contra BOX_Z");
    }

    /** **LOS DEFINES QUE SE PUBLICAN SON LOS DE JAVA, LOS TRES.** */    @Test
    void losDefinesPublicadosSonLosDeLaCaja() {
        String d = VoxelOccupancyBuffer.definesDeCaja();
        assertTrue(d.contains("#define ORG_CAJA_X " + VoxelOccupancyBuffer.BOX_X), "defines: " + d);
        assertTrue(d.contains("#define ORG_CAJA_Y " + VoxelOccupancyBuffer.BOX_Y), "defines: " + d);
        assertTrue(d.contains("#define ORG_CAJA_Z " + VoxelOccupancyBuffer.BOX_Z), "defines: " + d);
        int filas = (int) Math.ceil(Math.sqrt(VoxelOccupancyBuffer.SLOTS));
        assertTrue(d.contains("#define ORG_SOMBRA_FILAS " + filas),
                "defines: " + d + " (esperaba ORG_SOMBRA_FILAS " + filas + ")");
    }

    /**
     * **LA CAJA SE NORMALIZA A LOS TRES TAMANOS PROBADOS.**
     *
     * <p>Un archivo con 23 (o 999, o 0) no puede dejar el juego en un estado a medias: se redondea al
     * tamano conocido mas cercano y el arranque sigue. Los tres importan porque cada uno mueve el
     * atlas: 16 -> 4.096 px de alto, 20 -> 8.000, 24 -> 13.824. (o_-)</p>
     */
    @Test
    void laCajaSeNormalizaALosTresTamanosProbados() {
        assertEquals(16, VoxelOccupancyBuffer.normalizarCaja(0));
        assertEquals(16, VoxelOccupancyBuffer.normalizarCaja(16));
        assertEquals(20, VoxelOccupancyBuffer.normalizarCaja(17));
        assertEquals(20, VoxelOccupancyBuffer.normalizarCaja(20));
        assertEquals(24, VoxelOccupancyBuffer.normalizarCaja(21));
        assertEquals(24, VoxelOccupancyBuffer.normalizarCaja(24));
        assertEquals(24, VoxelOccupancyBuffer.normalizarCaja(999));
    }

    private static int reserva(String src, String eje) {        Matcher m = Pattern.compile("#ifndef ORG_CAJA_" + eje + "\\s*\\n#define ORG_CAJA_" + eje + " (\\d+)")
                .matcher(src.replace("\r", ""));
        assertTrue(m.find(), "no encuentro el `#ifndef`/`#define` de reserva de ORG_CAJA_" + eje);
        return Integer.parseInt(m.group(1));
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.ISO_8859_1).replace("\r", "");
    }
}
