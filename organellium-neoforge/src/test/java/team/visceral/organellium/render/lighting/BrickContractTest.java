// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL CONTRATO GLSL <-> JAVA DE LUMINA DISPERSA.
//
// POR QUE EXISTE: `organellium_brick.glsl` es un ESPEJO de `BrickPool`. Si una sola formula se separa -una
// constante, un desplazamiento, un multiplicador- el vertice busca el brick en OTRO slot y no lo encuentra
// AUNQUE ESTE ESCRITO. Eso no da error: da LUZ QUE NO APARECE. Es la familia de la landmine 111, y ningun
// test de comportamiento la ve (hace falta GPU y una captura).
//
// COMO LO CAZA: NO compara texto literal. **Extrae los numeros del shader** (la base FNV, el primo, el
// multiplicador de avalancha y los dos desplazamientos) y **rehace el hash con ellos**, exigiendo que
// coincida con `BrickPool.mezclar` sobre miles de claves. Falla si alguien toca el shader, si alguien toca
// el Java, o si los dos se tocan en direcciones distintas. En milisegundos en vez de en una corrida.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrickContractTest {

    private static final String BRICK = "/assets/vulkanmod/shaders/include/organellium_brick.glsl";
    private static final String ATLAS = "/assets/vulkanmod/shaders/include/organellium_brick_atlas.glsl";
    private static final String TERRAIN_VSH = "/assets/vulkanmod/shaders/basic/terrain/terrain.vsh";

    @Test
    void lasConstantesDelShaderSonLasDeLaCpu() throws Exception {
        String src = leer(BRICK);
        assertEquals(BrickPool.BITS_EJE, constante(src, "BRICK_BITS_EJE"));
        assertEquals((1 << BrickPool.BITS_EJE) - 1, constante(src, "BRICK_MASCARA_EJE"));
        assertEquals(BrickPool.LIMITE_EJE, constante(src, "BRICK_LIMITE_EJE"));
        assertEquals(BrickPool.BITS_SLOT, constante(src, "BRICK_BITS_SLOT"));
        assertEquals(BrickPool.MASCARA_SLOT, constante(src, "BRICK_MASCARA_SLOT"));
        assertEquals(BrickPool.MASCARA_ETIQUETA, constante(src, "BRICK_MASCARA_ETIQUETA"));
        assertEquals(BrickPool.TAG_INVALIDO, constante(src, "BRICK_TAG_INVALIDO"),
                "el valor RESERVADO tiene que viajar igual a los dos lados");
    }

    @Test
    void laPalabraCabeEn32BitsYLaClaveTambien() {
        assertEquals(32, BrickPool.BITS_ETIQUETA + BrickPool.BITS_SLOT,
                "etiqueta + slot ocupan la palabra entera");
        assertTrue(3 * BrickPool.BITS_EJE <= 32,
                "la clave de 3 ejes tiene que caber en un uint (GLSL no tiene int64 en el vertice)");
    }

    /**
     * **EL GATE QUE IMPORTA**: el hash del SHADER, con los numeros del SHADER, da el mismo entero que
     * `BrickPool.mezclar` para la misma clave. (o_O)
     */
    @Test
    void elHashDelShaderDaLoMismoQueElDeLaCpu() throws Exception {
        String src = leer(BRICK);
        int base = hex(src, "uint h = (0x[0-9A-Fa-f]+)u;");
        int primo = hex(src, "\\(h \\^ x\\) \\* (0x[0-9A-Fa-f]+)u;");
        int avalancha = hex(src, "h \\*= (0x[0-9A-Fa-f]+)u;");
        int[] giros = dosEnteros(src, "h \\^= h >> (\\d+)u;");
        assertEquals(3, contar(src, "* 0x01000193u"), "el primo se aplica a x, y, z (tres veces)");

        for (int i = -400; i <= 400; i++) {
            int clave = BrickPool.claveDe(i, (i * 7) % 250, -(i * 13) % 250);
            if (clave < 0) {
                continue;
            }
            assertEquals(BrickPool.mezclar(clave),
                    hashDelShader(clave, base, primo, avalancha, giros[0], giros[1]),
                    "el hash del shader y el de la CPU divergen para la clave " + clave);
        }
        for (int b : new int[]{-256, -255, -1, 0, 1, 254, 255}) {
            int clave = BrickPool.claveDe(b, b, b);
            assertEquals(BrickPool.mezclar(clave),
                    hashDelShader(clave, base, primo, avalancha, giros[0], giros[1]),
                    "el borde de la ventana (" + b + ") tiene que hashear igual");
        }
    }

    /** El slot se deriva del hash en LOS DOS lados, y la etiqueta remapea el valor reservado. (o_-) */
    @Test
    void elSlotYLaEtiquetaSeDerivanIgualEnLosDosLados() throws Exception {
        String src = leer(BRICK);
        assertTrue(src.contains("return orgBrickHash(clave) & BRICK_MASCARA_SLOT;"),
                "el slot en el shader tiene que ser `orgBrickHash(clave) & BRICK_MASCARA_SLOT`");
        assertTrue(src.contains("e == BRICK_TAG_INVALIDO ? BRICK_TAG_INVALIDO - 1u : e"),
                "la etiqueta tiene que remapear el valor reservado (si no, un atlas virgen casa)");
        assertTrue(src.contains("bool orgBrickTiene(usampler2D atlas, uint clave, out uint slot)"),
                "la consulta tiene que comprobar el tag del slot antes de dar el brick por bueno");
    }

    /** El espejo completo y en 32 bits. (o_-) */
    @Test
    void elEspejoTraeLasSietePiezasYNoSeSaleDe32Bits() throws Exception {
        String src = leer(BRICK);
        for (String fn : new String[]{
                "orgBrickDentro", "orgBrickClave", "orgBrickHash", "orgBrickSlotDe",
                "orgBrickEtiqueta", "orgBrickTiene"}) {
            assertTrue(src.contains(fn + "("), "falta " + fn + "() en el espejo");
        }
        assertFalse(src.contains("int64_t"), "nada de int64_t: el vertice no debe partir el hash");
        assertFalse(src.contains("double"), "nada de double");
    }

    /** El vertice del terreno compila los DOS includes (si no, el espejo es codigo muerto). (o_-) */
    @Test
    void elVerticeDelTerrenoCompilaElEspejo() throws Exception {
        String src = leer(TERRAIN_VSH);
        int atlas = src.indexOf("#include \"organellium_brick_atlas.glsl\"");
        int brick = src.indexOf("#include \"organellium_brick.glsl\"");
        assertTrue(atlas >= 0, "terrain.vsh tiene que incluir organellium_brick_atlas.glsl");
        assertTrue(brick >= 0, "terrain.vsh tiene que incluir organellium_brick.glsl");
        assertTrue(atlas < brick,
                "EL ORDEN IMPORTA: brick.glsl usa orgBrickTagTexel/orgBrickTagDe del atlas");
    }

    /** El descriptor del atlas: campo, binding y selector dicen lo mismo. (o_-) */
    @Test
    void elDescriptorDelAtlasLlevaElMismoNumeroEnLosTresSitios() throws Exception {
        Class<?> pipeline = Class.forName(
                "net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainPipelineBase");
        java.lang.reflect.Field campo = pipeline.getDeclaredField("Sampler11");
        net.vulkanmod.vulkan.shader.pipeline.Sampler annotation =
                campo.getAnnotation(net.vulkanmod.vulkan.shader.pipeline.Sampler.class);
        assertTrue(annotation != null, "`Sampler11` tiene que llevar @Sampler(...)");
        assertEquals(11, annotation.binding(), "el binding declarado");
        assertEquals(11, net.vulkanmod.vulkan.shader.SamplerTextureSlot.getTextureIdx("Sampler11"),
                "SamplerTextureSlot tiene que mapear `Sampler11` -> 11 (lo resuelve por NOMBRE)");
        assertEquals(BrickAtlasGpu.SLOT, annotation.binding(),
                "y `BrickAtlasGpu.SLOT` es el que se enlaza cada frame");
    }

    // ---- utilidades ----

    /**
     * **EL TILE DEL REPARTO ES EL DEL ANILLO, NO EL DE LA CAJA.** Medido el 18-11: el A/B atlas contra
     * bricks dejaba 1,58 % de pixeles con diferencia &gt;0,05 en REGIONES RECTANGULARES del tamano de un
     * brick, con la luma global 4,8 % mas baja. El reparto pasaba `slot` (el INDICE DE LA CAJA, 0..255)
     * como posicion del tile, mientras el atlas de secciones indexa por el ANILLO (`orgRingSlot` =
     * seccion de mundo modulo la caja). El brick se llenaba con la luz de OTRA seccion: el tag casaba
     * (la clave si es la correcta) y el dato no, y el sintoma se diagnostica como "el muestreo esta mal".
     */
    @Test
    void elRepartoUsaElTileDelAnilloYNoElDeLaCaja() throws Exception {
        String src = new String(java.nio.file.Files.readAllBytes(java.nio.file.Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java")),
                java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(src.contains("int anillo = VoxelOccupancyBuffer.ringSlot(wx, wy, wz);"),
                "el reparto tiene que pedir el slot del ANILLO de la seccion de mundo");
        assertFalse(src.contains("BrickAtlasGpu.empaquetar(cb, composite, slot % tilesPorFila"),
                "no se puede pasar el indice de la CAJA como tile: el atlas indexa por anillo");
        assertTrue(src.contains("anillo % tilesPorFila, anillo / tilesPorFila"),
                "y el tile que se pasa es el del anillo");
    }

    /**
     * **EL INSTRUMENTO DE COBERTURA SE PINTA AL FINAL.** Su primera version asignaba `lightCol` dentro de
     * la composicion, y la composicion la sobrescribe despues (`min(total, 1)`): el modo `w = 6` pintaba
     * la luz normal y parecia no hacer nada (costo una corrida). Y los colores tienen que ser
     * INEQUIVOCOS: los modos 4 y 5 tambien dan rojo con el verde a cero, y dos mediciones se leyeron mal.
     */
    @Test
    void elInstrumentoDeCoberturaSeCalculaElTagElMismoYVaAlFinal() throws Exception {
        String src = leer(TERRAIN_VSH);
        int asignacion = src.indexOf("vertexColor = vec4(lightCol, Color.a);");
        int instrumento = src.indexOf("uint leido = orgBrickTagDe(texelFetch(Sampler11, orgBrickTagTexel(bslot), 0));");
        assertTrue(asignacion > 0 && instrumento > 0,
                "el instrumento tiene que calcular el TAG por su cuenta y pintarse antes de `vertexColor`");
        assertTrue(instrumento < asignacion,
                "si se pinta dentro de la composicion, `min(total, 1)` lo sobrescribe y parece que no"
                        + " hace nada (costo una corrida)");
        // [DELTA] P2 (2026-11-18): Y NO PUEDE DEPENDER DE `brickUsado`, que solo se asigna dentro de
        // `else if (u_FieldSky > 0.5)`: con `w = 6` el vertice entra en la PRIMERA rama de debug
        // (`w > 4.5`), nunca llega alli, y el instrumento pintaba "0 % de cobertura" con el camino
        // funcionando. Es la tercera vez que una medicion se lee mal por esto.
        int bloque = src.indexOf("uint leido = orgBrickTagDe");
        String cola = src.substring(bloque, Math.min(src.length(), bloque + 400));
        assertFalse(cola.contains("brickUsado"),
                "el instrumento no puede depender de `brickUsado`: con w=6 esa variable nunca se asigna"
                        + " (el vertice esta en la rama de debug) y la cobertura sale 0 % SIEMPRE");
        // Y las dos causas tienen que seguir separadas: R = hay etiqueta, G = coincide.
        assertTrue(cola.contains("leido != 0u ? 1.0 : 0.0") && cola.contains("leido == esperado ? 1.0 : 0.0"),
                "R = hay etiqueta, G = coincide: sin eso 'todo azul' no distingue franja vacia de clave mal");
    }

    private static String leer(String path) throws Exception {
        try (InputStream in = BrickContractTest.class.getResourceAsStream(path)) {
            assertTrue(in != null, "no se encuentra " + path);
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII).replace("\r", "");
        }
    }

    private static int constante(String src, String nombre) {
        Matcher m = Pattern.compile("const uint " + nombre + " = (\\d+)u;").matcher(src);
        assertTrue(m.find(), "no encuentro `const uint " + nombre + "` en el espejo");
        return Integer.parseInt(m.group(1));
    }

    /**
     * **LA CLAVE DEL VERTICE ES DE MUNDO, NO RELATIVA A LA CAMARA.** Medido el 18-11 con el instrumento
     * `u_OrgField.w = 6`: cobertura de bricks **0 %** con la feature encendida y `paquetes=1.073.664`.
     * La causa era que el vertice calculaba `floor(preWavePos / 8.0)` y `preWavePos` es la posicion
     * RELATIVA A LA CAMARA (`preWavePos = pos.xyz`), mientras `BrickPool.claveDe` recibe bricks DE
     * MUNDO. El tag nunca casaba, todo caia al atlas, y la captura salia IDENTICA: sin el instrumento
     * el defecto se habria dado por bueno ("los bricks funcionan").
     *
     * <p>Esta puerta es de TEXTO porque el fallo es una linea y su sintoma es "no cambia nada".</p>
     */
    @Test
    void laClaveDelVerticeEsDeMundoYNoRelativaALaCamara() throws Exception {
        String src = leer(TERRAIN_VSH);
        assertTrue(src.contains("vec3 mundoP = preWavePos + CameraWorldPos;"),
                "el vertice tiene que pasar a mundo antes de calcular la clave del brick: `preWavePos`"
                        + " es relativa a la camara y el slot/etiqueta son de MUNDO");
        assertFalse(src.contains("orgBrickClave(ivec3(floor(preWavePos / 8.0)))"),
                "la clave NO se calcula con `preWavePos` a secas: es la posicion relativa a la camara");
        assertTrue(src.contains("orgBrickClave(bpos)") && src.contains("ivec3(floor(mundoP / 8.0))"),
                "y `bpos` tiene que salir de la posicion de mundo");
    }

    /**
     * **[DELTA] S2 (2026-11-20) EL BRICK ESTA APAGADO POR DEFECTO, Y EL REPARTO NO SE PAGA.**
     *
     * <p>MEDIDO en `charco-cenital` (redondez por anillos, ver `BrickAtlasGpu.activo`): con el brick
     * encendido el charco de un lago de 9x9 daba `max/min` <b>3,03</b> a 10 bloques, <b>1,92</b> a 12,
     * <b>1,74</b> a 14; apagado, <b>1,45 / 1,36 / 1,19</b>. Los "cuadros de oscuridad" del reporte eran
     * el brick sirviendo una copia VIEJA del compuesto (su tag dice "de esta clave", no "fresca", y el
     * reparto solo corre `if (!dormir || escaleraEscribio)`).</p>
     *
     * <p>Esta puerta es de TEXTO porque el fallo es un literal y su sintoma es "no cambia nada":</p>
     * <ul>
     *   <li>el default de `activo()` tiene que ser `false` (y coincidir con lo que dice su javadoc);</li>
     *   <li>`repartirBricks` tiene que estar bajo `BrickAtlasGpu.activo()`: con la feature apagada el
     *       vertice no lee el atlas, asi que repartirlo son 256 dispatches por frame tirados.</li>
     * </ul>
     */
    @Test
    void elBrickEstaApagadoPorDefectoYSuRepartoNoSePaga() throws Exception {
        String atlas = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/BrickAtlasGpu.java"));
        assertTrue(atlas.contains("getBoolean(FLAG, false)"),
                "el default tiene que ser false: encendido deja cuadros de 8 bloques con luz vieja "
                        + "(medido el 20-11: max/min 3,03 contra 1,45)");
        assertFalse(atlas.contains("getBoolean(FLAG, true)"),
                "quedo el default encendido que contradecia su propio javadoc");
        String campo = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java"));
        assertTrue(campo.contains("&& BrickAtlasGpu.activo()"),
                "`repartirBricks` tiene que estar condicionado a `BrickAtlasGpu.activo()`");
        // [DELTA] DISECCION (2026-12-20): `activo()` es static final; si vuelve a leer el fichero por
        // frame son 0,24 ms de CPU medidos (dos Files.readAllLines por frame). (^_^)
        assertTrue(atlas.contains("private static final boolean ACTIVO"),
                "`activo()` tiene que salir de una constante leida una vez, no del archivo por frame");
        int iniActivo = atlas.indexOf("public static boolean activo()");
        int finActivo = atlas.indexOf("}", iniActivo);
        assertTrue(iniActivo >= 0 && !atlas.substring(iniActivo, finActivo).contains("OrganelliumFlags.get"),
                "`activo()` no puede llamar a `OrganelliumFlags` (releeria el archivo cada frame)");
    }

    private static int hex(String src, String regex) {
        Matcher m = Pattern.compile(regex).matcher(src);
        assertTrue(m.find(), "no encuentro el literal de la formula: " + regex);
        return Integer.parseUnsignedInt(m.group(1).substring(2), 16);
    }

    private static int[] dosEnteros(String src, String regex) {
        Matcher m = Pattern.compile(regex).matcher(src);
        int[] out = new int[2];
        for (int i = 0; i < 2; i++) {
            assertTrue(m.find(), "esperaba DOS apariciones de: " + regex);
            out[i] = Integer.parseInt(m.group(1));
        }
        return out;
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

    private static int hashDelShader(int clave, int base, int primo, int avalancha, int giro1, int giro2) {
        int x = (clave >>> (2 * BrickPool.BITS_EJE)) & ((1 << BrickPool.BITS_EJE) - 1);
        int y = (clave >>> BrickPool.BITS_EJE) & ((1 << BrickPool.BITS_EJE) - 1);
        int z = clave & ((1 << BrickPool.BITS_EJE) - 1);
        int h = base;
        h = (h ^ x) * primo;
        h = (h ^ y) * primo;
        h = (h ^ z) * primo;
        h ^= h >>> giro1;
        h *= avalancha;
        h ^= h >>> giro2;
        return h;
    }
}
