// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DEL BORRADO POR TILES: el atlas de sombra se borra donde se escribio, no entero.
//
// POR QUE EXISTE. MEDIDO con los cinco tramos de tarjeta: el tramo `fuentes` se lleva 2,5-3,4 ms de
// los ~5 de la luz, y dentro esta el borrado del atlas de sombra. Ese borrado barria el atlas ENTERO
// en cada frame -5.760 x 5.760 = 33 MB con el cubo por defecto- para despues proyectar CINCO
// siluetas. Ahora la CPU manda la lista de tiles que tocaron las entidades y el pase borra solo esos.
//
// LAS TRES COSAS QUE ESTE GATE VIGILA (las tres se pueden romper sin que falle nada visible al
// arrancar, que es la peor clase de fallo de este proyecto):
//
//   1) LA UNION CON EL FRAME ANTERIOR. Si un mob se va de la caja y solo se borrara lo de este frame,
//      su sombra se quedaria pintada PARA SIEMPRE.
//   2) EL FALLO SEGURO. Si la lista no cabe, se manda -1 y se barre el atlas entero: un borrado de
//      mas no se ve, uno de menos si.
//   3) EL ESPEJO DEL PUSH (16 palabras) Y EL DE LA ZONA 3 (`ENT_SLOT_BASE`). Si el shader y Java no
//      dicen lo mismo, `pushConstants` manda 4 bytes de menos y esto lee corrido: el pase queda vivo
//      pero escribiendo en tiles equivocados.
//
// ASCII puro. (x_x)

package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class SombraPorTilesTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path FUENTES = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/EntityShadowSources.java");
    private static final Path SHADER = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_shadow/field_shadow.csh");

    private static String leer(Path p) throws Exception {
        return Files.readString(p).replace("\r\n", "\n");
    }

    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        int b = src.indexOf(hasta, a + desde.length());
        assertTrue(a >= 0 && b > a, "no se encontro el bloque `" + desde + "`");
        return src.substring(a, b).replaceAll("(?m)//.*$", "");
    }

    /** **1) SE BORRAN LAS DOS LISTAS, LA DE AHORA Y LA DEL FRAME ANTERIOR.** */
    @Test
    void laListaIncluyeElFrameAnterior() throws Exception {
        String src = leer(FUENTES);
        String lista = entre(src, "private static void construirListaDeTiles(int nEntidades) {", "public static final boolean ENABLED");
        assertTrue(lista.contains("for (int i = 0; i < nSlotsAntes; i++)"),
                "la lista TIENE que incluir los tiles del frame anterior: si no, la sombra de un mob "
                        + "que se va de la caja se queda pintada para siempre");
        assertTrue(lista.contains("System.arraycopy(SLOTS_AHORA, 0, SLOTS_ANTES, 0, total);"),
                "y hay que guardar la de este frame para el siguiente");
        assertTrue(lista.contains("SLOT_STAMP[slot] == stampSlots"),
                "con dedup: las 27 vecinas de dos entidades cercanas son las mismas y no se pueden "
                        + "repetir en la lista");
    }

    /** **2) SI LA LISTA NO CABE, BARRE EL ATLAS ENTERO (nunca un borrado de menos).** */
    @Test
    void siNoCabeSeBarreEntero() throws Exception {
        String src = leer(FUENTES);
        String lista = entre(src, "private static void construirListaDeTiles(int nEntidades) {", "public static final boolean ENABLED");
        assertTrue(lista.contains("lastSlotCount = -1;"),
                "el fallo seguro es -1 = 'no cabe' => el pase hace el barrido completo de antes");
        String campo = leer(CAMPO);
        assertTrue(campo.contains("if (nSlots > 0) {"),
                "la rama por lista tiene que mirar el signo: <0 es el barrido completo");
        assertTrue(campo.contains("shadowPipeline.dispatch(cb, nSlots, 1, 1);"),
                "y con lista se despacha UN grupo por tile");
    }

    /** **3) EL ESPEJO: 16 palabras de push y la misma base de zona en los dos lados.** */
    @Test
    void elPushYLaZonaCuadran() throws Exception {
        String campo = leer(CAMPO);
        assertTrue(campo.contains("SHADOW_PUSH_SIZE = 16 * Integer.BYTES"),
                "el push del pase de sombra son 16 palabras (12 + nSlots + 3 de relleno)");
        assertTrue(campo.contains("SHADOW_PUSH.putInt(nSlots);"),
                "y nSlots tiene que ir en el push, o el shader lee lo que no es");

        String shader = leer(SHADER);
        assertTrue(shader.contains("uint nSlots;"), "el shader declara nSlots");
        assertTrue(shader.contains("const int ENT_SLOT_BASE = ENT_MAX * ENT_HEADER_UINTS "
                        + "+ ENT_MAX * ENT_MAX_CUBES * ENT_CUBE_UINTS;"),
                "la base de la zona 3 tiene que ser la MISMA formula que en Java");
        // Los cuatro numeros del SSBO, en los dos lados.
        assertTrue(shader.contains("const int ENT_MAX = 128;"), "ENT_MAX = 128");
        assertTrue(shader.contains("const int ENT_HEADER_UINTS = 8;"), "cabeceras de 8");
        assertTrue(shader.contains("const int ENT_MAX_CUBES = 12;"), "12 cajas");
        assertTrue(shader.contains("const int ENT_CUBE_UINTS = 6;"), "6 uints por caja");
        String fuentes = leer(FUENTES);
        assertTrue(fuentes.contains("SLOT_ZONE_BASE = MAX * HEADER_UINTS + MAX * MAX_CAJAS * CUBE_UINTS;"),
                "y en Java la zona 3 se deriva de las MISMAS constantes, no de un literal");
        assertFalse(shader.contains("nSlots = 4096"),
                "el tamano de la lista no puede cablearse en el shader: solo se usa el contador");
    }
}
