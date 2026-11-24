// [DELTA] R0 (2026-11-24): LA PUERTA DEL PACKING DE LA LUZ DEL VERTICE.
//
// QUE VIGILA: que el nibble que el SHADER lee sea el nibble que el BUILDER ESCRIBE.
//
// LA CADENA, verificada en codigo (no en foto):
//   1. vanilla `LightTexture.pack(block, sky)` = `block << 4 | sky << 20` (niveles 0..15).
//   2. el terreno usa `CustomVertexFormat.COMPRESSED_TERRAIN` (lo fija `RadiancePipeline`) =>
//      `VertexBuilder.CompressedVertexBuilder` mete la luz en un SHORT asi:
//      `l = (short) (((light >>> 8) & 0xFF00) | (light & 0xFF))`
//      => BLOQUE en los bits 4..7 y CIELO en los bits 12..15 de ese short.
//   3. el shader recibe `Position.a` (cuarto SHORT de la posicion) convertido a int CON EXTENSION
//      DE SIGNO.
//
// POR QUE HAY QUE FIJARLO: el 24-11 me equivoque dos veces seguidas con este contrato. Primero
// pase el muestreo a `UV2` (que es la coordenada del POM), y despues "arregle" el cielo a los bits
// 16..19 (que en el short son parte de la EXTENSION DE SIGNO, no del nivel). Las DOS veces
// compilaba, las DOS veces daba numeros plausibles y las DOS veces hubo que gastar una corrida para
// descubrirlo. Un instrumento que da un numero plausible es mas peligroso que uno que da basura.
//
// Y por que un test de FUENTE + espejo y no de comportamiento: el fallo solo se ve con el device y
// una foto no distingue "el nibble es correcto" de "el campo tapa el error". La aritmetica, en
// cambio, se puede ejecutar aqui, y la forma del builder se puede leer de su fuente. (x_x)
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LightPackingTest {

    /** El include de la luz: los dos muestreos del lightmap. */
    private static final String LUZ = "/assets/vulkanmod/shaders/include/light.glsl";

    /** Los tres shaders que muestrean el lightmap del terreno (el de bloques de otros mods incluido). */
    private static final List<String> TERRAIN = List.of(
            "/assets/vulkanmod/shaders/basic/terrain/terrain.vsh",
            "/assets/vulkanmod/shaders/basic/terrain/terrain_fade.vsh",
            "/assets/vulkanmod/shaders/sodium/block_shim.vsh");

    /** El escritor de la luz del vertice (compressed) y quien decide que se use ese formato. */
    private static final String BUILDER = "src/main/java/net/vulkanmod/render/vertex/VertexBuilder.java";
    private static final String RADIANCE = "src/main/java/net/vulkanmod/rendergraph/radiance/RadiancePipeline.java";

    /** @return el texto del recurso del classpath (lo mismo que empaqueta el jar). (o_-) */
    private static String leer(String ruta) {
        try (InputStream in = LightPackingTest.class.getResourceAsStream(ruta)) {
            assertNotNull(in, "falta el recurso " + ruta);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) {
            throw new AssertionError("no pude leer " + ruta, e);
        }
    }

    /**
     * El fuente de Java se lee del ARBOL (no del classpath): un test que se salta cuando no encuentra
     * el fichero es un test que nunca falla, asi que aqui se falla con el motivo escrito. (o_-)
     */
    private static String leerFuente(String relativo) {
        for (String base : new String[] {"", "organellium-neoforge/", "../organellium-neoforge/"}) {
            Path p = Path.of(base + relativo);
            if (Files.isRegularFile(p)) {
                try {
                    return Files.readString(p, StandardCharsets.UTF_8);
                } catch (java.io.IOException e) {
                    throw new AssertionError("no pude leer " + p, e);
                }
            }
        }
        throw new AssertionError("no encuentro el fuente `" + relativo + "` desde " + Path.of(".").toAbsolutePath()
                + ": si se movio, actualiza la ruta de este test (no lo desactives)");
    }

    /** El cuerpo de `CompressedVertexBuilder.vertex(...) { ... }`, sin comentarios. (o_-) */
    private static String cuerpoCompressedVertex() {
        String fuente = leerFuente(BUILDER);
        int clase = fuente.indexOf("class CompressedVertexBuilder");
        assertTrue(clase >= 0, BUILDER + ": no encuentro `CompressedVertexBuilder`");
        int ini = fuente.indexOf("public void vertex(long ptr", clase);
        assertTrue(ini > clase, BUILDER + ": no encuentro `vertex(...)` del builder comprimido");
        int abre = fuente.indexOf('{', ini);
        int nivel = 0;
        for (int p = abre; p < fuente.length(); p++) {
            char c = fuente.charAt(p);
            if (c == '{') {
                nivel++;
            } else if (c == '}') {
                nivel--;
                if (nivel == 0) {
                    return fuente.substring(abre, p + 1);
                }
            }
        }
        throw new AssertionError(BUILDER + ": `vertex` no cierra");
    }

    /** Emulacion de `bitfieldExtract` de GLSL sobre el int con signo que llega al shader. (o_-) */
    private static int nibble(int valor, int offset) {
        return (valor >>> offset) & 0xF;
    }

    /** Lo que hace `TerrainBufferBuilder` con `light = LightTexture.pack(block, sky)`. (o_-) */
    private static int comprimido(int light) {
        return (short) (((light >>> 8) & 0xFF00) | (light & 0xFF));
    }

    /** `LightTexture.pack(block, sky)` de vanilla (verdad de codigo en build/_extract). (o_-) */
    private static int packVanilla(int block, int sky) {
        return block << 4 | sky << 20;
    }

    /**
     * EL ESPEJO ARITMETICO. Para todo par de niveles, el short comprimido deja el BLOQUE en 4..7 y el
     * CIELO en 12..15, y `Position.a` (con extension de signo) los conserva.
     */
    @Test
    void elBloqueVaEn4YElCieloEn12() {
        for (int cielo = 0; cielo <= 15; cielo++) {
            for (int bloque = 0; bloque <= 15; bloque++) {
                int a = comprimido(packVanilla(bloque, cielo));
                assertEquals(bloque, nibble(a, 4),
                        "cielo=" + cielo + " bloque=" + bloque + ": el nibble 4..7 no devuelve el bloque");
                assertEquals(cielo, nibble(a, 12),
                        "cielo=" + cielo + " bloque=" + bloque + ": el nibble 12..15 no devuelve el cielo");
            }
        }
    }

    /**
     * LA TRAMPA QUE ME TUMBO: el short se extiende con SIGNO, asi que sus bits altos se llenan de unos
     * en cuanto el bit 15 vale 1 (o sea, en cuanto el CIELO es >= 8, porque el cielo vive en 12..15).
     * Leer el cielo en 16..19 da una ESCALERA DE DOS VALORES -- 15 si el cielo llega a 8 y 0 si no --
     * que a cielo abierto (15) parece correcta. Este test deja escrito el porque.
     */
    @Test
    void losBits16NoSonElCieloSonLaExtensionDeSigno() {
        // Cielo lleno y bloque lleno: 0xF0F0 con signo => todos los bits altos a 1, y 16..19 da 15.
        assertEquals(15, nibble(comprimido(packVanilla(15, 15)), 16),
                "el caso que me engano tiene que seguir siendo 15 en 16..19 (es la extension de signo)");
        // Cielo lleno y BLOQUE CERO: tambien 15, aunque el bloque no aporte nada: la extension de
        // signo depende del bit 15, que lo pone el cielo. Esto es lo que hace que a cielo abierto el
        // offset equivocado parezca bueno.
        assertEquals(15, nibble(comprimido(packVanilla(0, 15)), 16),
                "con el cielo a 15 y bloque 0, 16..19 tambien da 15: el error es invisible a cielo abierto");
        // La escalera: 16..19 da 15 con cielo >= 8 y 0 por debajo, sea cual sea el cielo REAL.
        for (int cielo = 0; cielo <= 15; cielo++) {
            int a = comprimido(packVanilla(0, cielo));
            assertEquals(cielo >= 8 ? 15 : 0, nibble(a, 16),
                    "cielo=" + cielo + ": 16..19 solo puede dar 15 o 0 (extension de signo), no el nivel");
            assertEquals(cielo, nibble(a, 12), "cielo=" + cielo + ": 12..15 es el unico que da el nivel exacto");
        }
    }

    /**
     * LA MITAD DE JAVA: la forma del builder comprimido. Si alguien cambia esos desplazamientos, el
     * shader deja de entender el vertice (y no avisa).
     */
    @Test
    void elBuilderComprimidoMeteCieloArribaYBloqueAbajo() {
        String cuerpo = cuerpoCompressedVertex().replaceAll("(?m)//.*$", "").replaceAll("\\s+", " ");
        assertTrue(cuerpo.contains("light >>> 8"),
                "el builder tiene que desplazar la luz 8 a la derecha para sacar el byte alto (el CIELO)."
                        + " Cuerpo: " + cuerpo);
        assertTrue(cuerpo.contains("& 0xFF00"),
                "el builder tiene que quedarse con el byte alto (mascara 0xFF00). Cuerpo: " + cuerpo);
        assertTrue(cuerpo.contains("light & 0xFF"),
                "el builder tiene que quedarse con el byte bajo (el BLOQUE). Cuerpo: " + cuerpo);
        assertTrue(cuerpo.contains("memPutShort(ptr + 6"),
                "la luz va en el 4o SHORT de la posicion (ptr + 6), que es `Position.a`. Cuerpo: " + cuerpo);
    }

    /**
     * EL CAMINO USADO (landmine 79): los offsets de arriba solo valen si el terreno usa el formato
     * COMPRIMIDO. Con el formato de 32 bytes la luz va en `UV2` y `Position.a` no la lleva. Si alguien
     * cambia el formato, este test tiene que caerse para que nadie siga midiendo el camino viejo.
     */
    @Test
    void elTerrenoUsaElFormatoComprimido() {
        String radiance = leerFuente(RADIANCE).replaceAll("(?m)//.*$", "");
        assertTrue(radiance.contains("setTerrainVertexFormat(CustomVertexFormat.COMPRESSED_TERRAIN)"),
                RADIANCE + ": el terreno tiene que usar COMPRESSED_TERRAIN; si cambia, los offsets de"
                        + " light.glsl (4 y 12) y el atributo `Position.a` dejan de valer");
    }

    /**
     * LA MITAD DE GLSL: los dos muestreos leen esos dos nibbles. Ni 16..19 (mi error) ni 20..23
     * (el pack de vanilla sin comprimir) son validos en este formato.
     */
    @Test
    void losMuestreosLeenElBloqueEn4YElCieloEn12() {
        String luz = leer(LUZ).replaceAll("(?m)//.*$", "");
        assertTrue(luz.contains("bitfieldExtract(uv, 4, 4)"),
                "falta la lectura del BLOQUE en 4..7 en " + LUZ);
        assertTrue(luz.contains("bitfieldExtract(uv, 12, 4)"),
                "falta la lectura del CIELO en 12..15 en " + LUZ + " (es donde lo deja el builder comprimido)");
        assertFalse(luz.contains("bitfieldExtract(uv, 16, 4)"),
                "16..19 NO es el cielo en el formato comprimido: es parte de la extension de signo del"
                        + " short, y solo coincide a cielo lleno con bloque lleno (landmine: me engano)");
        assertFalse(luz.contains("bitfieldExtract(uv, 20, 4)"),
                "20..23 es el offset del pack de vanilla SIN comprimir: aqui el short ya lo movio");
    }

    /**
     * EL ATRIBUTO. `Position.a` ES la luz en el formato comprimido y `UV2` es la coordenada del POM.
     * Este test existe porque yo mismo lo cambie a UV2 --compilaba y daba numeros plausibles--.
     */
    @Test
    void elTerrenoMuestreaElLightmapConLaPosicion() {
        for (String ruta : TERRAIN) {
            String s = leer(ruta).replaceAll("(?m)//.*$", "");
            assertTrue(s.contains("sample_lightmap2(Sampler2, Position.a)"),
                    ruta + ": el muestreo tiene que usar `Position.a` (la luz del vertice); `UV2` es la"
                            + " coordenada del POM y da un numero plausible pero falso");
            assertFalse(s.contains("sample_lightmap2(Sampler2, orgLuzUV2"),
                    ruta + ": `orgLuzUV2` fue un diagnostico equivocado mio; no puede volver");
        }
    }
}
