// [DELTA] S5-L128-fix (2026-11-23) EL GATE DEL LIMITE DE LA MASCARA DE TILES VALIDOS.
//
// POR QUE EXISTE (el bug medido el 23-11, y costó la tarde): `tileValido` cortaba con `slot >= 256`,
// un numero de cuando el atlas tenia 256 tiles. Con BOX=20 hay 8000 slots, asi que respondia FALSE
// para 7744 secciones y sus DOS consumidores se apagaban sin un solo error:
//   - el COMPOSITO (`field_splat`) copiaba `baked = 0` y escribia CERO sobre el campo (el terreno lee
//     ese composito => "la luz es pura vanilla, sin color"),
//   - la GI (`field_gi`) leia el mismo cero.
// El atlas HORNEADO seguia perfecto (la sonda leia el naranja de la antorcha), que es justo lo que
// hacia el diagnostico tan confuso: el dato existia, pero nadie lo copiaba.
//
// Es la familia de las landmines 106/107 y del gate de al lado (`FieldTileIndexTest`): una constante
// de tamano que cambia y un sitio que se queda atras. No hay gate de COMPORTAMIENTO posible (hace
// falta GPU y una foto), asi que el gate es TEXTUAL y de CONSTANTES. (x_x)

package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class FieldMaskBoundsTest {

    private static final String MASK = "/assets/vulkanmod/shaders/include/organellium_mask.glsl";
    private static final String ATLAS = "/assets/vulkanmod/shaders/include/organellium_atlas.glsl";
    private static final String SPLAT = "/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh";
    private static final String GI = "/assets/vulkanmod/shaders/basic/field_gi/field_gi.csh";

    /**
     * EL LIMITE DE `tileValido` SALE DE `SLOTS`, NUNCA DE UN NUMERO.
     *
     * <p>`slot >= 256` compila, pasa los tests de comportamiento y APAGA la luz entera. Lo unico que
     * lo delata es que el limite es un literal. (o_O)</p>
     */
    @Test
    void elLimiteDeLaMascaraSaleDeSlots() throws Exception {
        String src = leer(MASK);

        assertTrue(src.contains("slot >= int(SLOTS)"),
                "tileValido tiene que cortar con `slot >= int(SLOTS)`, no con un numero");

        // Y ningun literal como limite en la comparacion del slot.
        for (String linea : src.split("\n")) {
            if (!linea.contains("slot >=")) {
                continue;
            }
            assertFalse(Pattern.compile("slot\\s*>=\\s*\\d").matcher(linea).find(),
                    "limite literal en la mascara (tiene que ser SLOTS): " + linea.trim());
        }
    }

    /**
     * LOS DOS CONSUMIDORES INCLUYEN EL ATLAS ANTES DE LA MASCARA.
     *
     * <p>`SLOTS` se declara en `organellium_atlas.glsl`; si un consumidor incluye la mascara primero,
     * el shader no compila (que seria un fallo ruidoso, pero mejor cazarlo aqui que en la captura).
     * (o_-)</p>
     */
    @Test
    void losConsumidoresIncluyenElAtlasAntesDeLaMascara() throws Exception {
        // El atlas puede llegar DIRECTO (`field_gi`) o por `organellium_occlusion.glsl`
        // (`field_splat`). Lo que importa es que este ANTES de la mascara.
        for (String shader : List.of(SPLAT, GI)) {
            String src = leer(shader);
            int mask = src.indexOf("#include \"organellium_mask.glsl\"");
            int atlas = src.indexOf("#include \"organellium_atlas.glsl\"");
            int occlusion = src.indexOf("#include \"organellium_occlusion.glsl\"");
            int proveedor = (atlas >= 0 && (occlusion < 0 || atlas < occlusion)) ? atlas : occlusion;
            assertTrue(mask >= 0, shader + ": no incluye la mascara");
            assertTrue(proveedor >= 0 && proveedor < mask,
                    shader + ": el atlas (directo o por la oclusion) tiene que ir ANTES de la mascara,"
                            + " porque declara SLOTS");
        }
        // Y la oclusion, que es el proveedor indirecto, lo incluye de verdad.
        assertTrue(leer("/assets/vulkanmod/shaders/include/organellium_occlusion.glsl")
                        .contains("#include \"organellium_atlas.glsl\""),
                "organellium_occlusion.glsl tiene que incluir el atlas (declara SLOTS)");
    }

    /**
     * EL ATLAS DICE EL MISMO NUMERO DE SLOTS QUE JAVA.
     *
     * <p>`SLOTS` del shader, `VoxelOccupancyBuffer.SLOTS` y el tamano de la mascara (un bit por slot)
     * son tres espejos del mismo numero. (???)</p>
     */
    @Test
    void elNumeroDeSlotsDiceLoMismoEnJavaYEnElShader() throws Exception {
        String atlas = leer(ATLAS);
        assertTrue(atlas.contains("const uint SLOTS = uint(BOX_X * BOX_Y * BOX_Z);"),
                "el atlas tiene que derivar SLOTS de BOX_X*BOX_Y*BOX_Z (una formula, no un numero)");

        // [DELTA] LUMINA PERF (2026-12-02): la caja ya no es un literal en el shader: el numero de
        // RESERVA vive en `#define ORG_CAJA_*` (el que inyecta Java cuando compila) y `BOX_*` lo
        // deriva. Se compara la reserva, que es lo que usaria una compilacion sin defines.
        int slots = VoxelOccupancyBuffer.SLOTS;
        int boxX = entero(atlas, "#define ORG_CAJA_X (\\d+)");
        int boxY = entero(atlas, "#define ORG_CAJA_Y (\\d+)");
        int boxZ = entero(atlas, "#define ORG_CAJA_Z (\\d+)");
        assertEquals(slots, boxX * boxY * boxZ, "BOX_X*BOX_Y*BOX_Z tiene que ser SLOTS");
    }

    private static String leer(String path) throws Exception {
        try (InputStream in = FieldMaskBoundsTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("\r", "");
        }
    }

    /** El valor de una constante ENTERA del GLSL (con un grupo de captura). (o_-) */
    private static int entero(String src, String regex) {
        Matcher m = Pattern.compile(regex).matcher(src);
        assertTrue(m.find(), "no encuentro la constante: " + regex);
        return Integer.parseInt(m.group(1));
    }
}
