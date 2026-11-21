// [DELTA] S3/S4 (2026-11-20) - Module: neoforge
//
// LA PUERTA DEL BORRADO: la escalera no puede volver y la caja no puede volver a ser un literal.
//
// POR QUE EXISTE: subir la caja de 8x4x8 a 16x4x16 costo CINCO corridas porque el tamano de la caja
// estaba escrito a mano en cuatro sitios y NINGUNO daba error: el campo se apagaba entero (SLOTS del
// shader), una cuarta parte no se recomponia (mascaras de 8 ints) o el atlas de sombra se escribia
// fuera. Es la familia "un numero que vive en N sitios" (landmine 175) con el sintoma de "no cambia
// nada". Esta puerta es de TEXTO y es barata: si alguien vuelve a cablear la caja, se entera aqui y no
// en una foto.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SinEscaleraTest {

    private static final Path SHADERS = Path.of(
            "src/main/resources/assets/vulkanmod/shaders");
    private static final Path JAVA = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r", "");
    }

    /**
     * **LOS FICHEROS DE LA ESCALERA NO EXISTEN.**
     *
     * <p>S3 no la apago: la borro. Un `field_ladder.csh` que vuelve a aparecer con su registro de
     * emisores sería la cuarta capa otra vez, y el compuesto ya tiene dos escritores (el near y el far).
     * (o_-)</p>
     */
    @Test
    void losFicherosDeLaEscaleraNoExisten() {
        for (String f : new String[]{
                "basic/field_ladder/field_ladder.csh",
                "../lighting/LadderEmitters.java",
                "../lighting/LadderHeights.java",
                "../lighting/LadderCache.java",
                "../lighting/ArbolLuz.java",
                "../lighting/CascadeGather.java"}) {
            if (f.endsWith(".csh")) {
                assertFalse(Files.exists(SHADERS.resolve(f)), "la escalera se borro en S3: " + f);
            } else {
                assertFalse(Files.exists(JAVA.resolve(f)), "la escalera se borro en S3: " + f);
            }
        }
    }

    /**
     * **LA CAJA SE DERIVA EN LOS SHADERS.** `SLOTS` es el numero de secciones del anillo y lo usan el
     * horneado, el splat, el blur y el far tier. Escrito a mano, una caja nueva lo deja mintiendo.
     */
    @Test
    void slotsSeDerivaDeLaCajaEnElShader() throws Exception {
        String atlas = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        assertTrue(atlas.contains("const uint SLOTS = uint(BOX_X * BOX_Y * BOX_Z);"),
                "SLOTS tiene que derivarse de BOX_* (medido: con `256u` el horneado se cayo entero)");
        assertFalse(atlas.contains("const uint SLOTS = 256u"),
                "quedo el literal de la caja vieja");
    }

    /**
     * **EL ATLAS DE SOMBRA CUBRE EL ANILLO ENTERO**: `SHADOW_TILES_ROW = ceil(sqrt(SLOTS))` y el mismo
     * numero en Java y en los dos shaders (`tileX = slot % SHADOW_TILES_ROW`).
     */
    @Test
    void elAtlasDeSombraCubreTodasLasSecciones() throws Exception {
        int slots = VoxelOccupancyBuffer.SLOTS;
        int esperado = (int) Math.ceil(Math.sqrt(slots));
        assertEquals(OrganelliumField.SHADOW_TILES_ROW, esperado,
                "SHADOW_TILES_ROW tiene que ser ceil(sqrt(SLOTS)): con 16 tiles y 1.024 secciones,"
                        + " `slot / 16` llega a 63 y el atlas solo tiene 16 filas");
        String atlas = leer(SHADERS.resolve("include/organellium_atlas.glsl"));
        assertTrue(atlas.contains("const int SHADOW_TILES_ROW = " + esperado + ";"),
                "el include tiene que declarar SHADOW_TILES_ROW = " + esperado);
        for (String f : new String[]{"include/organellium_shadow.glsl",
                "basic/field_shadow/field_shadow.csh"}) {
            String src = leer(SHADERS.resolve(f));
            assertFalse(src.contains("slot % 16") || src.contains("slot / 16"),
                    f + ": el tile de la sombra sale de 16 constantes, no de SHADOW_TILES_ROW");
        }
    }

    /**
     * **LAS MASCARAS SON DE `SLOTS` BITS.** Con 8 ints (256 bits) las secciones 256..1023 no se
     * recomponian nunca: la luz se quedaba vieja en pantalla sin un solo error.
     */
    @Test
    void lasMascarasSonDeSlotsBits() throws Exception {
        String campo = leer(JAVA.resolve("OrganelliumField.java"));
        assertTrue(campo.contains("MASK_INTS = (VoxelOccupancyBuffer.SLOTS + 31) / 32"),
                "MASK_INTS tiene que derivarse de SLOTS");
        assertFalse(campo.contains("new int[8]"),
                "quedan mascaras de 8 ints (256 bits) con una caja de 1.024 secciones");
        assertFalse(campo.contains("slot < 256"),
                "`slot < 256` deja las secciones 256..1023 sin marcar para recomponer");
    }
}
