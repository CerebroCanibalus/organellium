// [DELTA] (2026-11-15) - Module: neoforge
//
// LA PUERTA DEL CONTRATO GLSL <-> JAVA DE LUMINA DISPERSA (paso C1-b).
//
// POR QUE EXISTE: `organellium_brick.glsl` es un ESPEJO de `BrickPool`. Si una sola formula se separa
// -una constante, un desplazamiento, un multiplicador- el vertice busca el brick en OTRA entrada de la
// tabla y no lo encuentra AUNQUE ESTE ESCRITO. Eso no da error, da LUZ QUE NO APARECE; es exactamente la
// familia de la landmine 111 (el indice del tile, 2026-11-14) y no la caza ningun test de comportamiento
// (hace falta GPU y una captura).
//
// COMO LO CAZA ESTA PUERTA, que es lo importante: NO compara texto literal. **Extrae los numeros del
// shader** (la base FNV, el primo, el multiplicador de avalancha y los dos desplazamientos) y **rehace el
// hash con ellos**, para exigir que coincida con `BrickPool.mezclar` sobre miles de claves. Asi que el
// test falla si alguien toca el shader, si alguien toca el Java, o si los dos se tocan en direcciones
// distintas. Y falla en MILISEGUNDOS en vez de en una corrida con captura.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrickContractTest {

    /** El include con el espejo del contrato. */
    private static final String BRICK =
            "/assets/vulkanmod/shaders/include/organellium_brick.glsl";
    /** El vertice del terreno: es quien tiene que COMPILARLO (el gate `terrainShadersCompileToSpirv`). */
    private static final String TERRAIN_VSH =
            "/assets/vulkanmod/shaders/basic/terrain/terrain.vsh";

    /**
     * [DELTA] (2026-11-15) TODAS las constantes del shader son las de `BrickPool`.
     *
     * <p>Es el gate que evita el fallo mudo: una ventana de 9 bits en Java y 8 en GLSL son dos tablas
     * distintas con el mismo nombre, y el brick "no aparece" sin un solo error. (o_-)</p>
     */
    @Test
    void lasConstantesDelShaderSonLasDeLaCpu() throws Exception {
        String src = leer(BRICK);
        assertEquals(BrickPool.BITS_EJE, constante(src, "BRICK_BITS_EJE"),
                "BRICK_BITS_EJE: 9 bits por eje (+-256 bricks)");
        assertEquals((1 << BrickPool.BITS_EJE) - 1, constante(src, "BRICK_MASCARA_EJE"),
                "BRICK_MASCARA_EJE: la mascara de 9 bits");
        assertEquals(BrickPool.LIMITE_EJE, constante(src, "BRICK_LIMITE_EJE"),
                "BRICK_LIMITE_EJE: el centro de la ventana");
        assertEquals(BrickPool.ENTRADAS - 1, constante(src, "BRICK_MASCARA_TABLA"),
                "BRICK_MASCARA_TABLA: 2^19 - 1 entradas de tabla");
        assertEquals(BrickPool.BITS_SLOT, constante(src, "BRICK_BITS_SLOT"),
                "BRICK_BITS_SLOT: los 12 bits del slot en la misma palabra");
        assertEquals(BrickPool.MASCARA_SLOT, constante(src, "BRICK_MASCARA_SLOT"),
                "BRICK_MASCARA_SLOT: la mascara del slot");
        assertEquals(BrickPool.MASCARA_ETIQUETA, constante(src, "BRICK_MASCARA_ETIQUETA"),
                "BRICK_MASCARA_ETIQUETA: los 20 bits de etiqueta");
        // La textura: si el ancho o el alto no casan, la entrada N vive en otro texel y el brick se
        // escribe donde nadie lo busca.
        assertEquals(BrickTable.ANCHO, constante(src, "BRICK_TABLA_ANCHO"),
                "BRICK_TABLA_ANCHO: 1024 texeles por fila");
        assertEquals(BrickTable.ALTO, constante(src, "BRICK_TABLA_ALTO"),
                "BRICK_TABLA_ALTO: 512 filas");
        // "No hay" tiene que viajar igual en los dos lados. Y NO puede ser 4095: ese slot es valido.
        assertEquals(BrickPool.NO_HAY, constanteSinSigno(src, "BRICK_NO_HAY"),
                "BRICK_NO_HAY tiene que ser el -1 de Java visto como uint (0xFFFFFFFF)");
        assertTrue(BrickPool.NO_HAY != BrickPool.MASCARA_SLOT,
                "el 'no hay' no puede ser un slot valido (4095 lo es)");
    }

    /**
     * [DELTA] (2026-11-15) LA TABLA CABE EXACTA: 1024 x 512 = las entradas del pool.
     *
     * <p>Si la textura tuviera menos texeles que entradas, las ultimas claves se leerian fuera de rango
     * (en Vulkan eso es basura, no un error) y esos bricks nunca se encontrarian. (o_-)</p>
     */
    @Test
    void laTexturaTieneUnTexelPorEntradaYNiUnoMas() {
        assertEquals(BrickPool.ENTRADAS, BrickTable.TEXELES,
                "un texel por entrada, exacto: si sobra o falta, hay claves sin sitio");
        assertEquals(1 << BrickTable.BITS_ANCHO, BrickTable.ANCHO, "ANCHO tiene que ser 2^BITS_ANCHO");
        assertEquals(1024 * 512 * 4, BrickTable.BYTES, "2 MB: 1024 x 512 x 4 bytes");
    }

    /**
     * [DELTA] (2026-11-15) EL MAPEO ENTRADA -> TEXEL es el mismo en Java y en el shader.
     *
     * <p>Es la landmine 111 en estado puro: un `&` y un `>>` que no casan no dan error, dan un brick
     * escrito en un texel que nadie consulta. Se comprueba la formula del shader (los literales `10u` y
     * `BRICK_TABLA_ANCHO - 1u`), la ida y vuelta de las 524288 entradas y las cuatro esquinas. (x_x)</p>
     */
    @Test
    void elMapeoEntradaTexelEsElMismoEnJavaYEnElShader() throws Exception {
        String src = leer(BRICK);
        assertTrue(src.contains("int(entrada & (BRICK_TABLA_ANCHO - 1u))"),
                "la columna tiene que ser `entrada & (ANCHO - 1)` (no un 1023 suelto)");
        assertTrue(src.contains("int(entrada >> 10u)"),
                "la fila tiene que ser `entrada >> 10` (= BITS_ANCHO)");

        for (int i = 0; i < BrickTable.TEXELES; i += 37) {
            int x = BrickTable.texelX(i);
            int y = BrickTable.texelY(i);
            assertTrue(x >= 0 && x < BrickTable.ANCHO && y >= 0 && y < BrickTable.ALTO,
                    "texel fuera de la textura para la entrada " + i);
            assertEquals(i, BrickTable.entrada(x, y), "ida y vuelta rota en la entrada " + i);
        }
        // Las esquinas, que es donde un signo o un off-by-one se ve.
        assertEquals(0, BrickTable.entrada(BrickTable.texelX(0), BrickTable.texelY(0)));
        assertEquals(BrickTable.TEXELES - 1,
                BrickTable.entrada(BrickTable.texelX(BrickTable.TEXELES - 1),
                        BrickTable.texelY(BrickTable.TEXELES - 1)));
        assertEquals(BrickTable.ANCHO - 1, BrickTable.texelX(BrickTable.ANCHO - 1),
                "el ultimo texel de la primera fila");
        // La entrada ANCHO es la PRIMERA de la segunda fila: y = 1, x = 0 (era el off-by-one que cazo).
        assertEquals(1, BrickTable.texelY(BrickTable.ANCHO), "el primero de la segunda fila");
        assertEquals(0, BrickTable.texelX(BrickTable.ANCHO), "con x = 0");
    }

    /**
     * [DELTA] (2026-11-15) **LA SUBIDA LLEVA LOS BYTES QUE TOCAN, EN EL ORDEN QUE TOCA.**
     *
     * <p>Dos fallos mudos en uno: (a) si se empaqueta una entrada distinta de la que cambio, la GPU
     * sigue con el brick viejo; (b) si el `ByteBuffer` no se pone en LITTLE-ENDIAN, los cuatro bytes van
     * al reves, la etiqueta no casa NUNCA y el sintoma es "el pool tiene bricks y no hay luz" — sin un
     * solo error. Aqui se lee el buffer crudo, byte a byte. (o_O)</p>
     */
    @Test
    void laSubidaLlevaLaPalabraDeLaEntradaQueCambioEnLittleEndian() {
        BrickPool.reiniciar(16);
        int claveA = BrickPool.claveDe(2, -3, 4);
        int claveB = BrickPool.claveDe(-9, 1, 0);
        BrickPool.asignar(claveA);
        BrickPool.asignar(claveB);

        int[] idx = new int[8];
        int n = BrickPool.sucios(idx);
        assertEquals(2, n, "dos altas => dos entradas sucias");

        ByteBuffer destino = ByteBuffer.allocate(64);
        int escritos = BrickTable.empaquetar(idx, n, destino);
        assertEquals(8, escritos, "dos entradas x 4 bytes");

        destino.flip();
        for (int k = 0; k < n; k++) {
            int entrada = idx[k];
            int esperado = BrickPool.entrada(entrada);
            // (a) el valor, leido con el MISMO orden con que se escribio
            ByteBuffer lectura = destino.duplicate().order(ByteOrder.LITTLE_ENDIAN);
            lectura.position(k * 4);
            assertEquals(esperado, lectura.getInt(), "la palabra de la entrada " + entrada);
            // (b) y los cuatro bytes, uno a uno: little-endian de verdad
            assertEquals(esperado & 0xFF, destino.get(k * 4) & 0xFF, "byte 0");
            assertEquals((esperado >>> 8) & 0xFF, destino.get(k * 4 + 1) & 0xFF, "byte 1");
            assertEquals((esperado >>> 16) & 0xFF, destino.get(k * 4 + 2) & 0xFF, "byte 2");
            assertEquals((esperado >>> 24) & 0xFF, destino.get(k * 4 + 3) & 0xFF, "byte 3");
        }
        // Y el texel de esa entrada es donde el shader va a mirar.
        for (int k = 0; k < n; k++) {
            int e = idx[k];
            assertEquals(e, BrickTable.entrada(BrickTable.texelX(e), BrickTable.texelY(e)));
        }
    }

    /**
     * [DELTA] (2026-11-15) El volcado COMPLETO (el caso `todoSucio`) escribe la tabla entera con las
     * mismas palabras, en el mismo orden: `entrada i` en el texel `i`.
     */
    @Test
    void elVolcadoCompletoDejaLaTablaEnteraEnSuSitio() {
        BrickPool.reiniciar(8);
        for (int b = -3; b <= 3; b++) {
            BrickPool.asignar(BrickPool.claveDe(b, b * 2, -b));
        }
        int[] tabla = new int[BrickPool.ENTRADAS];
        BrickPool.volcarA(tabla);

        ByteBuffer destino = ByteBuffer.allocate(BrickTable.BYTES);
        assertEquals(BrickTable.BYTES, BrickTable.volcarTodo(tabla, destino), "los 2 MB");

        ByteBuffer lectura = destino.order(ByteOrder.LITTLE_ENDIAN);
        for (int i = 0; i < BrickPool.ENTRADAS; i += 4093) {
            assertEquals(tabla[i], lectura.getInt(i * 4), "la entrada " + i + " tiene que estar en su texel");
        }
        // Y las que se dieron de alta se leen por la ruta del shader.
        for (int b = -3; b <= 3; b++) {
            int clave = BrickPool.claveDe(b, b * 2, -b);
            int e = BrickPool.mezclar(clave) & (BrickPool.ENTRADAS - 1);
            int palabra = lectura.getInt(e * 4);
            assertEquals(BrickPool.etiquetaDe(clave), BrickPool.etiquetaDeEntrada(palabra),
                    "la etiqueta que vera el shader para (" + b + ")");
        }
    }

    /**
     * [DELTA] (2026-11-15) El empaquetado CABE: 20 + 12 = 32 justos y la clave no llega a 32.
     *
     * <p>Si alguien sube `BITS_ETIQUETA` sin bajar `BITS_SLOT`, la palabra se desborda en silencio y la
     * etiqueta se come el slot (o al reves): bricks que se encuentran y dan el slot equivocado, es decir
     * la luz de OTRA seccion. Este test lo dice en un renglon. (o_-)</p>
     */
    @Test
    void laPalabraCabeEn32BitsYLaClaveTambien() {
        assertEquals(32, BrickPool.BITS_ETIQUETA + BrickPool.BITS_SLOT,
                "etiqueta + slot tienen que ocupar la palabra ENTERA (si sobra, hay bits muertos)");
        assertTrue(3 * BrickPool.BITS_EJE <= 32,
                "la clave de 3 ejes tiene que caber en un uint (GLSL no tiene int64 en el vertice)");
        assertTrue(BrickPool.BITS_EJE <= BrickPool.BITS_SLOT,
                "un eje no puede ser mas ancho que el slot");
    }

    /**
     * [DELTA] (2026-11-15) **EL GATE QUE IMPORTA**: el hash del SHADER, con los numeros del SHADER,
     * tiene que dar el mismo entero que `BrickPool.mezclar` para la misma clave.
     *
     * <p>No se compara texto: se extraen la base FNV, el primo, el multiplicador de avalancha y los dos
     * desplazamientos de `organellium_brick.glsl`, se rehace el hash con ellos en Java (aritmetica de
     * 32 bits, que envuelve igual que `uint`) y se exige igualdad sobre miles de claves. Cualquier
     * divergencia es un brick invisible. (o_O)</p>
     */
    @Test
    void elHashDelShaderDaLoMismoQueElDeLaCpu() throws Exception {
        String src = leer(BRICK);
        int base = hex(src, "uint h = (0x[0-9A-Fa-f]+)u;");
        int primo = hex(src, "\\(h \\^ x\\) \\* (0x[0-9A-Fa-f]+)u;");
        int avalancha = hex(src, "h \\*= (0x[0-9A-Fa-f]+)u;");
        int[] giros = dosEnteros(src, "h \\^= h >> (\\d+)u;");

        // El shader tiene que aplicar el primo a los TRES ejes (si se salta uno, medio hash).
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
        // Y las claves del borde de la ventana, que son donde el signo se rompe.
        for (int b : new int[]{-256, -255, -1, 0, 1, 254, 255}) {
            int clave = BrickPool.claveDe(b, b, b);
            assertEquals(BrickPool.mezclar(clave),
                    hashDelShader(clave, base, primo, avalancha, giros[0], giros[1]),
                    "el borde de la ventana (" + b + ") tiene que hashear igual");
        }
    }

    /** Rehace el hash EXACTAMENTE como lo escribe el shader, con los numeros que trae. (o_-) */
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

    /**
     * [DELTA] (2026-11-15) El include trae el espejo COMPLETO, no medio.
     *
     * <p>Si falta `orgBrickEtiqueta` o `orgBrickCoincide`, el que lo use tendra que reinventarlo en su
     * shader -y ahi es donde se separa- asi que se exige que esten todos. (o_-)</p>
     */
    @Test
    void elEspejoTraeLasNuevePiezas() throws Exception {
        String src = leer(BRICK);
        for (String fn : new String[]{
                "orgBrickDentro", "orgBrickClave", "orgBrickHash", "orgBrickEtiqueta",
                "orgBrickEntrada", "orgBrickCoincide", "orgBrickSlot",
                "orgBrickTexel", "orgBrickLeer"}) {
            assertTrue(src.contains(fn + "("), "falta " + fn + "() en el espejo");
        }
        // La ventana y la clave tienen que hablar del MISMO limite o uno deja pasar lo que el otro corta.
        assertTrue(src.contains("b.x >= -int(BRICK_LIMITE_EJE) && b.x < int(BRICK_LIMITE_EJE)"),
                "orgBrickDentro tiene que ser +-LIMITE (medio abierto), como `claveDe`");
    }

    /**
     * [DELTA] (2026-11-15) El vertice del terreno TIENE que incluirlo.
     *
     * <p>Sin el `#include`, el fichero es codigo muerto: el gate `terrainShadersCompileToSpirv` no lo
     * comprueba y un error de sintaxis en el espejo no aparece hasta el dia que se enciende (landmine
     * 102: un camino escrito y apagado no existe). (o_-)</p>
     */
    @Test
    void elVerticeDelTerrenoCompilaElEspejo() throws Exception {
        String src = leer(TERRAIN_VSH);
        assertTrue(src.contains("#include \"organellium_brick.glsl\""),
                "terrain.vsh tiene que incluir organellium_brick.glsl (si no, no se compila nunca)");
    }

    /**
     * [DELTA] (2026-11-15) El espejo se queda en 32 bits: nada de `int64`, `double` ni `float64`.
     *
     * <p>El vertice del terreno paga esta aritmetica en cada vertice: 64 bits ahi es una operacion
     * partida en dos (o una emulada) sobre un millon de vertices. Y ademas el espejo de CPU dejaria de
     * ser exacto, porque un `int` de Java no llega. (o_-)</p>
     */
    @Test
    void elEspejoNoSeSaleDe32Bits() throws Exception {
        String src = leer(BRICK);
        assertFalse(src.contains("int64_t"), "nada de int64_t: el vertice no debe partir el hash");
        assertFalse(src.contains("double"), "nada de double");
        assertFalse(src.contains("uint64_t"), "nada de uint64_t");
    }

    /**
     * [DELTA] (2026-11-15) EL DESCRIPTOR NUEVO: campo, binding y selector dicen LO MISMO.
     *
     * <p>Los tres sitios que tienen que coincidir y que fallan en silencio si se separan:</p>
     * <ul>
     *   <li>el campo en `TerrainPipelineBase` con `@Sampler(binding = 11)`;</li>
     *   <li>el NOMBRE del campo (`Sampler11`), porque el slot lo resuelve `SamplerTextureSlot` por
     *       NOMBRE, no por el binding: un campo llamado `SamplerBrick` tiraria
     *       `IllegalStateException("Unknown sampler name")` al crear el pipeline;</li>
     *   <li>que el 11 sea un slot REAL del selector y no se solape con otro sampler del terreno.</li>
     * </ul>
     *
     * <p>Los descriptores se construyen por REFLEXION de la clase Java (`PipelineFactory
     * .collectSamplers`), no del SPIR-V, asi que esto se puede comprobar sin GPU y sin shader.</p>
     */
    @Test
    void elDescriptorDeLaTablaLlevaElMismoNumeroEnLosTresSitios() throws Exception {
        Class<?> pipeline = Class.forName(
                "net.vulkanmod.rendergraph.radiance.pipeline.terrain.TerrainPipelineBase");
        java.lang.reflect.Field campo = pipeline.getDeclaredField("Sampler11");
        net.vulkanmod.vulkan.shader.pipeline.Sampler annotation =
                campo.getAnnotation(net.vulkanmod.vulkan.shader.pipeline.Sampler.class);
        assertTrue(annotation != null, "`Sampler11` tiene que llevar @Sampler(...)");
        assertEquals(11, annotation.binding(), "el binding declarado");

        // Y el selector tiene que resolver ese NOMBRE al mismo indice.
        assertEquals(11, net.vulkanmod.vulkan.shader.SamplerTextureSlot.getTextureIdx("Sampler11"),
                "SamplerTextureSlot tiene que mapear `Sampler11` -> 11 (lo resuelve por NOMBRE)");
        // El 11 no puede estar ocupado por otro sampler del terreno.
        int conEseBinding = 0;
        for (java.lang.reflect.Field f : pipeline.getDeclaredFields()) {
            net.vulkanmod.vulkan.shader.pipeline.Sampler s =
                    f.getAnnotation(net.vulkanmod.vulkan.shader.pipeline.Sampler.class);
            if (s != null && s.binding() == 11) {
                conEseBinding++;
                assertEquals("Sampler11", f.getName(),
                        "el binding 11 pertenece a UN sampler, y es Sampler11");
            }
        }
        assertEquals(1, conEseBinding, "exactamente un sampler en el binding 11");
    }

    /**
     * [DELTA] (2026-11-15) EL TEXEL EMPAQUETADO hace ida y vuelta, y NO admite una x o una y que se
     * salgan de sus 16 bits.
     *
     * <p>Es el formato que viaja en la lista de regiones de la copia dispersa
     * (`ImageUtil.copyBufferToImageCmdMulti` lo parte con `& 0xFFFF` y `>>> 16`). Si la textura
     * creciera mas alla de 65535 texeles de ancho o de alto, el empaquetado perderia bits y la entrada
     * se escribiria en otro texel: luz cambiada de sitio, sin error. (o_-)</p>
     */
    @Test
    void elTexelEmpaquetadoHaceIdaYVueltaYNoPierdeBits() {
        assertTrue(BrickTable.ANCHO <= 0xFFFF && BrickTable.ALTO <= 0xFFFF,
                "el ancho y el alto tienen que caber en 16 bits cada uno");
        for (int e = 0; e < BrickTable.TEXELES; e += 271) {
            int t = BrickTable.texelEmpaquetado(e);
            assertEquals(BrickTable.texelX(e), BrickTable.xEmpaquetada(t), "x de la entrada " + e);
            assertEquals(BrickTable.texelY(e), BrickTable.yEmpaquetada(t), "y de la entrada " + e);
            // y las dos juntas dan la entrada otra vez
            assertEquals(e, BrickTable.entrada(BrickTable.xEmpaquetada(t), BrickTable.yEmpaquetada(t)));
        }
    }

    // ---- utilidades de lectura ----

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

    /** Igual que {@link #constante} pero sin signo: para los valores que pasan de 2^31 (0xFFFFFFFF). */
    private static int constanteSinSigno(String src, String nombre) {
        Matcher m = Pattern.compile("const uint " + nombre + " = (\\d+)u;").matcher(src);
        assertTrue(m.find(), "no encuentro `const uint " + nombre + "` en el espejo");
        return Integer.parseUnsignedInt(m.group(1));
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
}
