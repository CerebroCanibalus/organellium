// [DELTA] (2026-10-28) - Module: neoforge
package net.vulkanmod.vulkan.shader;

import net.neoforged.fml.loading.FMLPaths;
import net.vulkanmod.Initializer;
import org.lwjgl.system.MemoryUtil;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * [DELTA] (2026-10-28) Cache de SPIR-V en DISCO. Paso 3 del track de render.
 *
 * <p><b>El hecho que lo justifica</b> (JFR, `jfr_jfr_muro_A`, 423 muestras de `main`):
 * {@code shaderc_compile_into_spv} aparece en <b>53 muestras = 12,5 %</b> del hilo de render en
 * arranque y carga de recursos, y <b>se repite entero en cada arranque</b> porque no habia cache.</p>
 *
 * <p><b>La clave del problema es la CLAVE</b>: cachear por nombre de fichero seria un error caro,
 * porque el mismo fichero compila distinto segun los {@code #define} que le pase el llamador y
 * segun el CONTENIDO de sus {@code #include}/{@code #moj_import}. Por eso la clave es un SHA-256 de
 * (version del formato + nombre + tipo + fuente ya reescrita + huella recursiva de los includes). Y
 * si la huella de includes no se puede garantizar (un {@code #include} que no sabemos resolver),
 * <b>no se cachea ese shader</b>: se compila. Un acierto falso seria un shader viejo en pantalla,
 * que es exactamente el fallo silencioso que el proyecto prohibe.</p>
 *
 * <p><b>Ante cualquier error de E/S la cache se apaga sola</b> y se avisa una vez: una cache nunca
 * puede romper el render.</p>
 *
 * <p>Bandera: {@code organellium.render.spirvcache} (default ON). Se publica en el log al primer
 * uso (ley L9).</p>
 */
final class SpirvCache {

    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.render.spirvcache", "true"));

    /**
     * Subir esto invalida TODAS las entradas. Obligatorio si cambian las opciones de compilacion
     * de {@link SPIRVUtils} (nivel de optimizacion, target env, auto-map locations). (o_o)
     */
    // [DELTA] LUMINA PERF (2026-12-03) **SUBE A 2: LOS SHADERS EDITADOS NO SE RECOMPILABAN.**
    //
    // MEDIDO en la sesion de las 13:46 (`run-client.log`): `[spirv] pedidos=46 aciertos=46
    // compilados=0` con `field_bake.csh` y `field_splat.csh` editados y presentes en el jar y en
    // `build/resources/main`. Y el campo se inicializo a las 13:47:47 SIN escribir un solo `.spv`.
    // O sea que la cache sirvio binarios viejos y los cambios de shader NO se ejecutaron: dos
    // corridas seguidas del General diciendo "no cambio nada" sobre codigo que nunca corrio.
    //
    // La clave YA hashea la fuente + los includes, asi que esto no deberia hacer falta; hasta
    // encontrar por que no basta, subir la version es la garantia barata: invalida TODO una vez
    // (~46 shaders, medio segundo de arranque) y deja el A/B sin ambiguedad. (x_x)
    private static final int CACHE_VERSION = 2;

    private static final String DIR_NAME = "organellium-cache";
    private static final String SUB_DIR = "spirv";

    private static Path dir;
    private static boolean broken;
    private static boolean announced;

    private static long hits;
    private static long misses;
    private static long defects;
    private static long cachedBytes;
    private static long compileNanos;

    private SpirvCache() {
    }

    /**
     * Clave de la compilacion, o {@code null} si no se puede garantizar (no se cachea).
     * La fuente que llega aqui YA paso por {@code rewriteLegacyReservedIdentifiers}, que es
     * justamente lo que ve shaderc. (⌒‿⌒)
     */
    static String keyFor(String filename, SPIRVUtils.ShaderKind kind, String source) {
        if (!active())
            return null;

        String includes = SPIRVUtils.includeFingerprint(source);

        if (includes == null)
            return null;

        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            feed(digest, "o1|" + CACHE_VERSION + "|" + filename + "|" + kind.name() + "|");
            feed(digest, source);
            feed(digest, "|incs|");
            feed(digest, includes);
            return toHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            disable("SHA-256 no disponible", e);
            return null;
        }
    }

    /** Devuelve el modulo ya compilado, o {@code null} si hay que compilar. Nunca lanza. */
    static synchronized SPIRVUtils.SPIRV read(String key) {
        if (key == null || !active())
            return null;

        Path file = dir().resolve(key + ".spv");

        if (!Files.isRegularFile(file))
            return null;

        try {
            byte[] bytes = Files.readAllBytes(file);

            // Un .spv de 0 bytes o desalineado no es un modulo: se trata como fallo y se recompila. (x_x)
            if (bytes.length < 20 || (bytes.length & 3) != 0) {
                defects++;
                Files.deleteIfExists(file);
                return null;
            }

            ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
            buffer.put(bytes);
            buffer.position(0);

            hits++;
            cachedBytes += bytes.length;

            if (!announced) {
                announced = true;
                Initializer.LOGGER.info("[spirv] cache on ({}), dir={}", "organellium.render.spirvcache=true", dir());
            }

            return new SPIRVUtils.SPIRV(MemoryUtil.memAddress(buffer), buffer);
        } catch (IOException | RuntimeException e) {
            disable("lectura de " + file, e);
            return null;
        }
    }

    /** Guarda el resultado. Nunca lanza: si falla, la proxima vez se compila. (u_u) */
    static synchronized void write(String key, ByteBuffer bytecode, long nanos) {
        if (!active())
            return;

        // [DELTA] (2026-10-28) El fallo cuenta ANTES de mirar la clave: un shader que NO se puede
        // cachear (un include que no sabemos resolver) tambien es un fallo de cache, y esconderlo
        // haria que el acierto pareciera mejor de lo que es. (o_o)
        misses++;
        compileNanos += nanos;

        if (key == null || bytecode == null)
            return;

        try {
            Path file = dir().resolve(key + ".spv");
            byte[] bytes = new byte[bytecode.remaining()];
            bytecode.duplicate().get(bytes);
            Files.write(file, bytes);

            if (!announced) {
                announced = true;
                Initializer.LOGGER.info("[spirv] cache on ({}), dir={}", "organellium.render.spirvcache=true", dir());
            }
        } catch (IOException | RuntimeException e) {
            disable("escritura en " + dir(), e);
        }
    }

    /**
     * Una linea por recarga de shaders. La llama {@code PipelineManager.initialize()} al terminar
     * `init()`, que es cuando ya se pidieron todos: es el unico punto con granularidad correcta. (^_^)
     */
    static synchronized void logSummary() {
        if (!ENABLED)
            return;

        long lookups = hits + misses;

        if (lookups == 0)
            return;

        Initializer.LOGGER.info(String.format(
                "[spirv] pedidos=%d aciertos=%d compilados=%d acierto=%.0f%% leidos=%dKB "
                        + "ms_compilado=%.1f rotos=%d",
                lookups, hits, misses, 100.0d * hits / lookups, cachedBytes / 1024L,
                compileNanos / 1_000_000.0d, defects));

        hits = 0;
        misses = 0;
        defects = 0;
        cachedBytes = 0;
        compileNanos = 0;
    }

    private static boolean active() {
        return ENABLED && !broken;
    }

    private static Path dir() {
        Path d = dir;

        if (d != null)
            return d;

        try {
            d = FMLPaths.GAMEDIR.get().resolve(DIR_NAME).resolve(SUB_DIR);
            Files.createDirectories(d);
        } catch (IOException | RuntimeException e) {
            disable("creacion de " + DIR_NAME + "/" + SUB_DIR, e);
            return Path.of(".", DIR_NAME, SUB_DIR);
        }

        dir = d;
        return d;
    }

    private static void disable(String where, Throwable t) {
        if (broken)
            return;

        broken = true;
        Initializer.LOGGER.warn("[spirv] cache APAGADA por fallo en {}: {}. Se compila siempre.", where,
                t.toString());
    }

    private static void feed(MessageDigest digest, String text) {
        digest.update(text.getBytes(StandardCharsets.UTF_8));
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);

        for (byte b : bytes) {
            builder.append(Character.forDigit((b >> 4) & 0xF, 16));
            builder.append(Character.forDigit(b & 0xF, 16));
        }

        return builder.toString();
    }
}