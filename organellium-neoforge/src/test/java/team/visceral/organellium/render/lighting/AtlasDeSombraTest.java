// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DEL ATLAS DE SOMBRA: QUE NO SE PIDA MEDIO GIGABYTE POR UN PASE APAGADO.
//
// EL DEFECTO QUE LA CREA (medido con `[memoria]` el 02-12): con la caja de 20 y el lattice 4 (el
// default del menu) el atlas de sombra salia de
//     46.080 x 46.080 = 2.025 MB
// porque el lado es `filas * ceil(sqrt(16N)) * 16N` = 90 * 8 * 64 y el numero de filas crecio con la
// caja (256 secciones => 16 filas => 8.192 px = 67 MB; 8.000 secciones => 90 filas => 46.080 px).
// Y el pase esta APAGADO por defecto (`organellium.lumina.entityShadows=false`), asi que no habia
// sintoma: solo 2 GB de VRAM reservados en cada arranque.
//
// TRES COSAS QUE NO SE PUEDEN VOLVER A ROMPER (una por test):
//   1. con las sombras apagadas, el atlas es de 1x1 y el shader NO muestrea (N = 0);
//   2. con las sombras encendidas, el lattice se RECORTA hasta que el atlas quepa en el tope;
//   3. el vertex usa las MISMAS filas que Java (`ORG_SOMBRA_FILAS`), no un 32 escrito a mano.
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

class AtlasDeSombraTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");
    private static final Path SHADOW = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/include/organellium_shadow.glsl");

    /**
     * **CON LAS SOMBRAS APAGADAS NO SE RESERVA NADA.** El `initShadowLayout` tiene que salir con el
     * atlas en 1x1 y el lattice en 0 (que es lo que el shader lee para no muestrear). (o_-)
     */
    @Test
    void conLasSombrasApagadasElAtlasEsDeUnTexel() throws Exception {
        String src = leer(CAMPO);
        String init = entre(src, "private static void initShadowLayout()", "private static int ladoDelAtlas(");
        assertTrue(init.contains("EntityShadowSources.ENABLED"),
                "el layout del atlas tiene que mirar si el pase esta encendido: si no, pide 2 GB por nada");
        assertTrue(init.contains("SHADOW_LATTICE = 0;"),
                "apagado => N = 0 en el UBO (el shader lo lee y devuelve 'sin sombra')");
        assertTrue(init.contains("SHADOW_ATLAS_W = 1;") && init.contains("SHADOW_ATLAS_H = 1;"),
                "apagado => atlas de 1x1, no del tamano que pida el lattice");
        // Y el shader respeta el 0: sin esto, la imagen de 1x1 se leeria con coordenadas de 46.080.
        String shadow = leer(SHADOW);
        assertTrue(shadow.contains("if (N < 1) {") && shadow.contains("return 1.0;"),
                "el shader tiene que salir con N < 1 (apagado) ANTES de tocar el atlas");
    }

    /**
     * **ENCENDIDAS, EL LATTICE SE RECORTA HASTA CABER.** La formula del lado es la misma que la del
     * include; si alguien la cambia en un solo lado, esta puerta no lo ve (no es aritmetica duplicada a
     * proposito), pero si ve que el recorte EXISTE y que usa el tope. (x_x)
     */
    @Test
    void encendidasElLatticeSeRecortaHastaCaber() throws Exception {
        String src = leer(CAMPO);
        assertTrue(src.contains("SHADOW_ATLAS_MAX = 8192"),
                "falta el tope de lado del atlas (8192 px = 67 MB)");
        String init = entre(src, "private static void initShadowLayout()", "private static int ladoDelAtlas(");
        assertTrue(init.contains("while (n > 1 && ladoDelAtlas(n) > SHADOW_ATLAS_MAX)"),
                "el recorte del lattice tiene que existir: sin el, la caja grande pide 2 GB");
        assertTrue(init.contains("LOGGER.warn"),
                "y tiene que DECIRLO en el log: un recorte silencioso es un cambio de calidad a escondidas");

        // El lado: filas * ceil(sqrt(16N)) * 16N, la misma cuenta que el include.
        String lado = entre(src, "private static int ladoDelAtlas(", "/**");
        assertTrue(lado.contains("SHADOW_TILES_ROW * grid * sub"),
                "la formula del lado tiene que ir por las FILAS del atlas, no por 16");
    }

    /**
     * **EL VERTEX USA LAS FILAS DE JAVA.** Estaba en 32 (la caja de 1.024 secciones) y Java en 90: la
     * sombra se leia del tile de OTRA seccion (solo se nota con el pase encendido, que no es el
     * default). Ahora las dos mitades dicen `ORG_SOMBRA_FILAS`. (x_x)
     */
    @Test
    void elVertexUsaLasFilasDeJava() throws Exception {
        String shadow = leer(SHADOW);
        assertFalse(sinComentarios(shadow).contains("slot % 32"),
                "volvio el 32 escrito a mano: con la caja de 20 las filas son 90");
        assertTrue(shadow.contains("int tileX = slot % ORG_SOMBRA_FILAS;"),
                "las filas del tile tienen que salir del define que inyecta Java");

        // Y la reserva del include (para las compilaciones sin defines) dice lo mismo que Java.
        int filas = (int) Math.ceil(Math.sqrt(VoxelOccupancyBuffer.SLOTS));
        Matcher m = Pattern.compile("#define ORG_SOMBRA_FILAS (\\d+)").matcher(shadow);
        assertTrue(m.find(), "el include no tiene la reserva de `ORG_SOMBRA_FILAS`");
        assertEquals(filas, Integer.parseInt(m.group(1)),
                "la reserva del shader de sombra y `SHADOW_TILES_ROW` de Java dicen cosas distintas");
    }

    private static String entre(String src, String desde, String hasta) {
        int a = src.indexOf(desde);
        assertTrue(a >= 0, "no encuentro `" + desde + "`");
        int b = src.indexOf(hasta, a + desde.length());
        return b < 0 ? src.substring(a) : src.substring(a, b);
    }

    private static String sinComentarios(String src) {
        StringBuilder sb = new StringBuilder();
        for (String linea : src.split("\n")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
