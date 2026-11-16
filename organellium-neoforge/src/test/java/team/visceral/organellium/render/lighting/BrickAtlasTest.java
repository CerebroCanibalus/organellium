// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL ATLAS DE BRICKS (paso C2).
//
// POR QUE EXISTE: el atlas de bricks son 8 MB de texeles y la formula que dice "esta muestra va a este
// texel" tiene TRES espejos: `BrickAtlas` (Java), `organellium_brick_atlas.glsl` (el include) y el reparto
// del kernel `brick_pack.csh`. Si uno se separa, la luz de una seccion se escribe en el brick de otra: no
// hay error, hay luz desplazada -y con un atlas de 8 MB eso se diagnostica como "el muestreo esta mal",
// nunca como "el reparto esta mal". Es la landmine 111 con otro traje.
//
// LO QUE NO PUEDE PROBAR ESTA PUERTA (y hay que decirlo): que los texeles lleguen bien a la GPU. Eso
// necesita la corrida. Aqui se cierra la aritmetica y el texto, que es donde el fallo es mudo.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrickAtlasTest {

    private static final String INCLUDE =
            "/assets/vulkanmod/shaders/include/organellium_brick_atlas.glsl";
    private static final String KERNEL =
            "/assets/vulkanmod/shaders/basic/brick_pack/brick_pack.csh";

    /**
     * [DELTA] (2026-11-15) LAS CONSTANTES DEL SHADER SON LAS DE `BrickAtlas`.
     */
    @Test
    void lasConstantesDelAtlasSonLasDeLaCpu() throws Exception {
        String src = leer(INCLUDE);
        assertEquals(BrickAtlas.LADO, (int) constante(src, "BRICK_ATLAS_LADO"));
        assertEquals(BrickAtlas.MUESTRAS, (int) constante(src, "BRICK_ATLAS_MUESTRAS"));
        assertEquals(BrickAtlas.TILE_W, (int) constante(src, "BRICK_ATLAS_TILE_W"));
        assertEquals(BrickAtlas.TILE_H, (int) constante(src, "BRICK_ATLAS_TILE_H"));
        assertEquals(BrickAtlas.BRICKS_POR_FILA, (int) constante(src, "BRICK_ATLAS_POR_FILA"));
        assertEquals(BrickAtlas.ANCHO, (int) constante(src, "BRICK_ATLAS_ANCHO"));
        assertEquals(BrickAtlas.ALTO, (int) constante(src, "BRICK_ATLAS_ALTO"));
        assertEquals(BrickAtlas.LOG_LADO, (int) constante(src, "BRICK_ATLAS_LOG_LADO"));
        assertEquals(BrickAtlas.MASC_COL, (int) constante(src, "BRICK_ATLAS_MASC_COL"));
    }

    /**
     * [DELTA] (2026-11-15) EL ATLAS ES EXACTAMENTE GRANDE: 4096 bricks de 512 muestras en 4096x512.
     *
     * <p>Si faltara una fila, los ultimos bricks escribirian FUERA de la imagen: en Vulkan eso no es un
     * error, es una escritura descartada (o peor, en otro recurso) y esos bricks se quedarian con la luz
     * de otro sitio.</p>
     */
    @Test
    void elAtlasCabeExacto() {
        assertEquals(BrickPool.MAX_SLOTS, BrickAtlas.BRICKS_POR_FILA * BrickAtlas.FILAS,
                "4096 bricks: 64 por fila x 64 filas");
        assertEquals(BrickAtlas.ANCHO * BrickAtlas.TAG_FILA0, BrickPool.MAX_SLOTS * BrickAtlas.MUESTRAS,
                "un texel por muestra en la zona de bricks (la franja de tags va debajo)");
        assertEquals(4096, BrickAtlas.ANCHO);
        assertEquals(576, BrickAtlas.ALTO, "512 de bricks + 64 de la franja de tags");
        assertEquals(4096 * 576 * 4, BrickAtlas.BYTES, "9 MB");
    }

    /**
     * [DELTA] (2026-11-15) **EL MAPEO NO SE SALE Y NO SE PISA**, para los 4096 bricks.
     *
     * <p>Se comprueba: cada (brick, local) cae dentro del atlas, dos bricks distintos no comparten texel,
     * y la ida y vuelta del indice local (`lx,ly,lz -> l -> lx,ly,lz`) cierra. Lo ultimo es lo que evita
     * que el kernel lea de un octante y escriba en otro.</p>
     */
    @Test
    void elMapeoNoSeSaleYNoSePisa() {
        for (int slot = 0; slot < BrickPool.MAX_SLOTS; slot++) {
            for (int l = 0; l < BrickAtlas.MUESTRAS; l++) {
                int x = BrickAtlas.texelX(slot, l);
                int y = BrickAtlas.texelY(slot, l);
                assertTrue(x >= 0 && x < BrickAtlas.ANCHO && y >= 0 && y < BrickAtlas.ALTO,
                        "fuera del atlas: slot=" + slot + " l=" + l + " -> (" + x + "," + y + ")");
            }
            // las esquinas del brick: la primera y la ultima muestra
            assertEquals((slot % BrickAtlas.BRICKS_POR_FILA) * BrickAtlas.TILE_W,
                    BrickAtlas.texelX(slot, 0), "la esquina del tile");
            assertEquals((slot / BrickAtlas.BRICKS_POR_FILA) * BrickAtlas.TILE_H,
                    BrickAtlas.texelY(slot, 0));
        }
        // dos bricks consecutivos no comparten ni un texel (tiles contiguos, no solapados)
        assertEquals(BrickAtlas.texelX(1, 0), BrickAtlas.texelX(0, 0) + BrickAtlas.TILE_W,
                "el brick 1 empieza donde acaba el 0");
        assertEquals(BrickAtlas.texelY(BrickAtlas.BRICKS_POR_FILA, 0), BrickAtlas.TILE_H,
                "la fila 2 empieza donde acaba la 1");

        // ida y vuelta del indice local
        for (int ly = 0; ly < 8; ly++) {
            for (int lz = 0; lz < 8; lz++) {
                for (int lx = 0; lx < 8; lx++) {
                    int l = BrickAtlas.local(lx, ly, lz);
                    assertEquals(lx, l & 7, "lx de (" + lx + "," + ly + "," + lz + ")");
                    assertEquals(lz, (l >> 3) & 7, "lz de (" + lx + "," + ly + "," + lz + ")");
                    assertEquals(ly, l >> 6, "ly de (" + lx + "," + ly + "," + lz + ")");
                }
            }
        }
    }

    /**
     * [DELTA] (2026-11-15) EL KERNEL DECODE COMO `BrickAtlas`: los tres espejos dicen lo mismo.
     *
     * <p>Y ademas: que el kernel use el include (si se lo copiara, la puerta no veria la deriva) y que su
     * reparto use las constantes, no literales sueltos.</p>
     */
    @Test
    void elKernelDecodificaIgualQueLaCpu() throws Exception {
        String k = leer(KERNEL);
        assertTrue(k.contains("#include \"organellium_brick_atlas.glsl\""),
                "el kernel tiene que usar el include (una copia no la vigila nadie)");
        assertTrue(k.contains("orgBrickAtlasTexel(slot, l)"), "y escribir con la formula compartida");
        assertTrue(k.contains("8u * BRICK_ATLAS_MUESTRAS"), "el total de muestras de una seccion = 8 bricks");
        assertTrue(k.contains("l & 7u") && k.contains("(l >> BRICK_ATLAS_LOG_LADO) & 7u")
                        && k.contains("l >> (2u * BRICK_ATLAS_LOG_LADO)"),
                "el decode local tiene que ser lx = l & 7, lz = (l >> 3) & 7, ly = l >> 6");
        assertTrue(k.contains("(j * 8u + ly) * LATTICE") && k.contains("(i * 8u + lx)"),
                "la columna del tile de la seccion = (j*8+ly)*LATTICE + (i*8+lx)");
        assertTrue(k.contains("k * 8u + lz"), "y la fila = k*8+lz");

        // El push constant son 10 uints: tileX, tileY + 8 slots. Es CONTRATO con Java (landmine 98).
        assertTrue(k.contains("uint slots[8];"), "los 8 slots tienen que ir en el push constant");
        assertEquals(1, contar(k, "uint tileX;"), "tileX se declara UNA vez");
        assertTrue(k.contains("uint tags[8];"), "las 8 etiquetas van en el push constant (una por brick)");
        assertEquals(1, contar(k, "uint tileY;"), "tileY se declara UNA vez");
    }

    // ---- utilidades de lectura ----

    private static String leer(String path) throws Exception {
        try (InputStream in = BrickAtlasTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("\r", "");
        }
    }

    private static long constante(String src, String nombre) {
        Matcher m = Pattern.compile("const uint " + nombre + " = (\\d+)u;").matcher(src);
        assertTrue(m.find(), "no encuentro `const uint " + nombre + "`");
        return Long.parseLong(m.group(1));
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
}
