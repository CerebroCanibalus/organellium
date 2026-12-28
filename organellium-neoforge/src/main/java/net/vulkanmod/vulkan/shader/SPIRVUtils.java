// [DELTA] 2026-10-19: fix del TERMINADOR NUL del include de shaderc (crasheaba el juego). Ver
// docs/plans/luz-vigente.md (F0). El marcador va en la CABECERA por convencion del vendor.
package net.vulkanmod.vulkan.shader;

import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.vulkanmod.compat.observer.CompatProfiler;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.NativeResource;
import org.lwjgl.util.shaderc.ShadercIncludeResolveI;
import org.lwjgl.util.shaderc.ShadercIncludeResult;
import org.lwjgl.util.shaderc.ShadercIncludeResultReleaseI;
import org.lwjgl.vulkan.VK12;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.StringTokenizer;
import java.util.regex.Pattern;

import static org.lwjgl.system.MemoryUtil.NULL;
import static org.lwjgl.system.MemoryUtil.memASCII;
import static org.lwjgl.system.MemoryUtil.memAlloc;
import static org.lwjgl.system.MemoryUtil.memFree;
import static org.lwjgl.system.MemoryUtil.memUTF8;
import static org.lwjgl.util.shaderc.Shaderc.*;

public class SPIRVUtils {
    private static final boolean DEBUG = false;
    private static final boolean OPTIMIZATIONS = true;
    private static final boolean AUTOREMAP_LOCATIONS = true;

    private static final int MAX_INCLUDE_DEPTH = 32;

    private static long compiler;
    private static long options;

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>DEFINES DEL MOTOR QUE SE INSERTAN AL COMPILAR.</b>
     *
     * <p><b>POR QUE EXISTE</b>: la CAJA del campo era un numero escrito a mano en el include GLSL
     * (`const int BOX_X = 20`) y otro en Java. Con el numero cableado en los dos lados, agrandar la
     * caja en Java dejaba el shader con el viejo y la luz caia en la seccion equivocada (la familia de
     * las landmines 106/111: compila, corre y dibuja otra cosa). Ahora el valor viaja desde
     * `VoxelOccupancyBuffer` como `#define` y hay UNA sola fuente.</p>
     *
     * <p><b>DONDE SE INSERTA</b>: justo DESPUES de la linea `#version`, que en GLSL tiene que ser la
     * primera directiva. Anteponerlo rompe la compilacion con un error que no dice nada del define.</p>
     *
     * <p><b>Y LA CACHE</b>: la clave de SPIR-V es un hash del FUENTE ya reescrito, asi que cambiar el
     * prefijo invalida las entradas viejas sola. Si se sirviera un shader cacheado con la caja anterior,
     * el sintoma seria "la luz esta corrida" solo en instalaciones con cache. (o_-)</p>
     */
    private static volatile String orgDefines = "";
    private static volatile String baseOrgDefines = "";
    private static volatile boolean terrain16;

    /** Fija los defines del motor. Idempotente: llamarlo dos veces con lo mismo no cuesta nada. */
    public static void setOrgDefines(String defines) {
        String nuevo = defines == null ? "" : defines.trim();
        if (nuevo.isEmpty()) {
            return;
        }
        if (!nuevo.equals(baseOrgDefines)) {
            baseOrgDefines = nuevo;
            recomponerDefines();
        }
    }

    /**
     * [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): activa `#define ORG_TERRAIN16 1` para que los
     * vertex shaders declaren `in uvec4 V16` y decodifiquen el formato de 16 B. Se conserva al
     * pasar los defines de la caja (que se reescriben al arrancar). (o_-)
     */
    public static void setTerrain16(boolean on) {
        if (terrain16 != on) {
            terrain16 = on;
            recomponerDefines();
        }
    }

    private static void recomponerDefines() {
        String d = baseOrgDefines;
        if (terrain16) {
            d = d.isEmpty() ? "#define ORG_TERRAIN16 1" : d + "\n#define ORG_TERRAIN16 1";
        }
        orgDefines = d;
    }

    /** El prefijo de defines vigente (para la telemetria y las puertas). */
    public static String orgDefines() {
        return orgDefines;
    }

    /**
     * Mete el prefijo de defines DESPUES de `#version` (ver {@link #orgDefines}). La aritmetica de
     * texto vive en {@link ShaderDefines}, que se prueba sin natives.
     */
    static String conDefinesDelMotor(String source) {
        String defines = orgDefines;
        if (defines.isEmpty()) {
            return source;
        }
        return ShaderDefines.insertar(source, defines);
    }

    private static final ShaderIncluder SHADER_INCLUDER = new ShaderIncluder();
    private static final ShaderReleaser SHADER_RELEASER = new ShaderReleaser();

    private static final long pUserData = 0;

    private static ObjectArrayList<String> includePaths;
    private static final Pattern RESERVED_SAMPLER_IDENTIFIER = Pattern.compile("\\bsampler\\b");

    private static float time = 0.0f; // Future debug tool

    static {
        initCompiler();
    }

    private static void initCompiler() {
        compiler = shaderc_compiler_initialize();

        if (compiler == NULL) {
            throw new RuntimeException("Failed to create shader compiler");
        }

        options = shaderc_compile_options_initialize();

        if(options == NULL) {
            throw new RuntimeException("Failed to create compiler options");
        }

        if (OPTIMIZATIONS)
            shaderc_compile_options_set_optimization_level(options, shaderc_optimization_level_performance);

        if (DEBUG)
            shaderc_compile_options_set_generate_debug_info(options);

        if (AUTOREMAP_LOCATIONS) // this fix legacy shaders loading, some of legacy shaders are using implicit locations which is not supported by default on vulkan
            shaderc_compile_options_set_auto_map_locations(options, true);

        shaderc_compile_options_set_target_env(options, shaderc_env_version_vulkan_1_2, VK12.VK_API_VERSION_1_2);
        shaderc_compile_options_set_include_callbacks(options, SHADER_INCLUDER, SHADER_RELEASER, pUserData);

        includePaths = new ObjectArrayList<>();
        addIncludePath("/assets/vulkanmod/shaders/include/");
        addIncludePath("/assets/minecraft/shaders/include/");
    }

    public static void addIncludePath(String path) {
        if(!path.endsWith("/")) path = path + "/";
        includePaths.add(path);
    }

    public static SPIRV compileShaderAbsoluteFile(String shaderFile, ShaderKind shaderKind) {
        try (InputStream is = openResource(shaderFile)) {
            if (is == null) throw new RuntimeException("Shader not found in classpath: " + shaderFile);

            String source = new String(is.readAllBytes(), StandardCharsets.UTF_8);

            return compileShader(shaderFile, source, shaderKind);
        } catch (IOException e) {
            e.printStackTrace();
        }
        return null;
    }

    public static SPIRV compileShader(String filename, String source, ShaderKind shaderKind) {
        long startTime = System.nanoTime();

        source = rewriteLegacyReservedIdentifiers(source);
        // [DELTA] LUMINA PERF (2026-12-02): los defines del motor (la CAJA) entran AQUI, antes de la
        // clave de cache, para que un cambio de caja invalide los SPIR-V guardados. (^_^)
        source = conDefinesDelMotor(source);

        // [DELTA] (2026-10-28) Cache de SPIR-V en disco (paso 3 del track de render: 12,5 % de las
        // muestras de `main` eran shaderc, y se repetia en cada arranque). La clave cubre fuente,
        // defines y CONTENIDO de los includes; si no se puede garantizar, key == null y se compila.
        String key = SpirvCache.keyFor(filename, shaderKind, source);

        if (key != null) {
            SPIRV cached = SpirvCache.read(key);

            if (cached != null)
                return cached;
        }

        long result = shaderc_compile_into_spv(compiler, source, shaderKind.kind, filename, "main", options);

        if (result == NULL) {
            throw new RuntimeException("Failed to compile shader " + filename + " into SPIR-V");
        }

        if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success) {
            throw new RuntimeException("Failed to compile shader " + filename + " into SPIR-V:\n" + shaderc_result_get_error_message(result));
        }

        long elapsed = System.nanoTime() - startTime;
        time += elapsed / 1000000.0f;

        recordCompileForProfiler(elapsed);

        SPIRV spirv = new SPIRV(result, shaderc_result_get_bytes(result));

        // [DELTA] (2026-10-28) Se guarda SOLO lo que compilo bien; el error de arriba ni llega aqui. (o_o)
        SpirvCache.write(key, spirv.bytecode(), elapsed);

        return spirv;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-03): PUBLICA EL RESUMEN DE LA CACHE DE SPIR-V.
     *
     * <p>POR QUE EXISTE: `PipelineManager.initialize` lo publica UNA vez, al cargar los pipelines
     * graficos. Los COMPUTES del campo se crean DESPUES (al entrar al mundo), asi que su
     * acierto/compilado no lo veia nadie: la sesion de las 13:46 dijo `compilados=0` y el campo
     * se inicializo 70 s despues sin que el log dijera si compilo. Sin este numero, "mi cambio de
     * shader no corre" y "corre y no cambia nada" se ven IDENTICO. (x_x)</p>
     */
    public static void logResumenEspirv() {
        SpirvCache.logSummary();
    }

    /**
     * [DELTA] (2026-10-28) Huella de los includes de una fuente, para la clave de la cache de
     * SPIR-V. Recorre {@code #moj_import} y {@code #include} (las dos formas que shaderc resuelve
     * por el callback) y acumula el contenido CRUDO de cada include, recursivamente: un edit en un
     * include tiene que cambiar la clave, o se sirve un shader viejo y no se ve nada.
     *
     * @return la huella, o {@code null} si hay una directiva que no sabemos resolver (entonces NO
     *         se cachea ese shader: se compila, que es lo correcto por defecto). (μ_μ)
     */
    static String includeFingerprint(String source) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return appendIncludes(digest, source, 0) ? toHex(digest.digest()) : null;
        } catch (NoSuchAlgorithmException e) {
            return null;
        }
    }

    private static boolean appendIncludes(MessageDigest digest, String source, int depth) throws NoSuchAlgorithmException {
        if (depth > MAX_INCLUDE_DEPTH)
            return false;

        String[] lines = source.split("\\R", -1);

        for (String line : lines) {
            String requested = parseAnyIncludePath(line);

            if (requested == null)
                continue;

            try (InputStream inputStream = openShaderInclude(requested)) {
                if (inputStream == null)
                    return false;

                byte[] content = inputStream.readAllBytes();
                digest.update(requested.getBytes(StandardCharsets.UTF_8));
                digest.update(content);

                if (!appendIncludes(digest, new String(content, StandardCharsets.UTF_8), depth + 1))
                    return false;
            } catch (IOException e) {
                return false;
            }
        }

        return true;
    }

    /** {@code #moj_import <x>} o {@code #include "x"} / {@code #include <x>}; null si no lo es. */
    private static String parseAnyIncludePath(String line) {
        String mojImport = parseMojImportPath(line);

        if (mojImport != null)
            return mojImport;

        StringTokenizer tokenizer = new StringTokenizer(line);

        if (!tokenizer.hasMoreTokens() || !"#include".equals(tokenizer.nextToken()))
            return null;

        if (tokenizer.countTokens() != 1)
            return null;

        String path = tokenizer.nextToken();

        if (path.length() < 3)
            return null;

        char open = path.charAt(0);
        char close = path.charAt(path.length() - 1);

        if ((open == '<' && close == '>') || (open == '"' && close == '"'))
            return path.substring(1, path.length() - 1);

        return null;
    }

    private static String toHex(byte[] bytes) {
        StringBuilder builder = new StringBuilder(bytes.length * 2);

        for (byte b : bytes) {
            int v = b & 0xFF;
            builder.append(Character.forDigit(v >>> 4, 16));
            builder.append(Character.forDigit(v & 0xF, 16));
        }

        return builder.toString();
    }

    private static void recordCompileForProfiler(long elapsed) {
        try {
            if (CompatProfiler.ENABLED) {
                CompatProfiler.shaderCompileCount++;
                CompatProfiler.spirvCompileTimeNanos += elapsed;
            }
        } catch (LinkageError ignored) {

        }
    }

    private static SPIRV readFromStream(InputStream inputStream) {
        try {
            byte[] bytes = inputStream.readAllBytes();
            ByteBuffer buffer = MemoryUtil.memAlloc(bytes.length);
            buffer.put(bytes);
            buffer.position(0);

            return new SPIRV(MemoryUtil.memAddress(buffer), buffer);
        } catch (Exception e) {
            e.printStackTrace();
        }
        throw new RuntimeException("unable to read inputStream");
    }

    private static final ThreadLocal<ClassLoader> PLUGIN_RESOURCE_LOADER = new ThreadLocal<>();

    static void withResourceClassLoader(ClassLoader loader, Runnable action) {
        ClassLoader previous = PLUGIN_RESOURCE_LOADER.get();
        PLUGIN_RESOURCE_LOADER.set(loader);
        try {
            action.run();
        } finally {
            PLUGIN_RESOURCE_LOADER.set(previous);
        }
    }

    private static InputStream openResource(String resourcePath) {
        String classLoaderPath = resourcePath.startsWith("/") ? resourcePath.substring(1) : resourcePath;

        ClassLoader pluginLoader = PLUGIN_RESOURCE_LOADER.get();
        if (pluginLoader != null) {
            InputStream stream = pluginLoader.getResourceAsStream(classLoaderPath);
            if (stream != null) {
                return stream;
            }
        }

        ClassLoader contextClassLoader = Thread.currentThread().getContextClassLoader();
        if (contextClassLoader != null) {
            InputStream stream = contextClassLoader.getResourceAsStream(classLoaderPath);
            if (stream != null) {
                return stream;
            }
        }
        return SPIRVUtils.class.getResourceAsStream(resourcePath);
    }

    private static InputStream openNamespacedShaderInclude(String requested) {
        String resourcePath = toNamespacedIncludePath(requested);
        if (resourcePath == null) {
            return null;
        }

        return openResource(resourcePath);
    }

    private static String toNamespacedIncludePath(String requested) {
        int namespaceSeparator = requested.indexOf(':');
        if (namespaceSeparator <= 0 || namespaceSeparator == requested.length() - 1) {
            return null;
        }

        String namespace = requested.substring(0, namespaceSeparator);
        String path = requested.substring(namespaceSeparator + 1);
        return "/assets/" + namespace + "/shaders/include/" + path;
    }

    private static InputStream openShaderInclude(String requested) {
        InputStream namespacedInclude = openNamespacedShaderInclude(requested);
        if (namespacedInclude != null) {
            return namespacedInclude;
        }

        for(String includePath : includePaths) {
            String fullPath = includePath + requested;
            InputStream include = openResource(fullPath);
            if(include != null) {
                return include;
            }
        }

        return null;
    }

    private static byte[] readIncludeBytes(InputStream inputStream) throws IOException {
        String source = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        return rewriteLegacyReservedIdentifiers(expandMojImports(source, 0)).getBytes(StandardCharsets.UTF_8);
    }

    static String rewriteLegacyReservedIdentifiers(String source) {
        return RESERVED_SAMPLER_IDENTIFIER.matcher(source).replaceAll("samplerTexture");
    }

    private static String expandMojImports(String source, int depth) throws IOException {
        if (depth > MAX_INCLUDE_DEPTH) {
            throw new IOException("Shader include depth exceeded " + MAX_INCLUDE_DEPTH);
        }

        String[] lines = source.split("\\R", -1);
        StringBuilder builder = new StringBuilder(source.length());

        for (int i = 0; i < lines.length; i++) {
            String importPath = parseMojImportPath(lines[i]);
            if (importPath != null) {
                builder.append(readShaderInclude(importPath, depth + 1));
            } else {
                builder.append(lines[i]);
            }

            if (i < lines.length - 1) {
                builder.append('\n');
            }
        }

        return builder.toString();
    }

    private static String readShaderInclude(String requested, int depth) throws IOException {
        try (InputStream inputStream = openShaderInclude(requested)) {
            if (inputStream == null) {
                throw new IOException("Unable to find nested include " + requested);
            }

            String source = new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
            return expandMojImports(source, depth);
        }
    }

    private static String parseMojImportPath(String line) {
        StringTokenizer tokenizer = new StringTokenizer(line);
        if (!tokenizer.hasMoreTokens()) {
            return null;
        }

        if (!"#moj_import".equals(tokenizer.nextToken())) {
            return null;
        }

        if (tokenizer.countTokens() != 1) {
            return null;
        }

        String importPath = tokenizer.nextToken();
        if (importPath.startsWith("<") && importPath.endsWith(">")) {
            return importPath.substring(1, importPath.length() - 1);
        }

        if (importPath.startsWith("\"") && importPath.endsWith("\"")) {
            return importPath.substring(1, importPath.length() - 1);
        }

        return importPath;
    }

    public enum ShaderKind {
        VERTEX_SHADER(shaderc_glsl_vertex_shader),
        GEOMETRY_SHADER(shaderc_glsl_geometry_shader),
        FRAGMENT_SHADER(shaderc_glsl_fragment_shader),
        COMPUTE_SHADER(shaderc_glsl_compute_shader),
        // [DELTA] TAMIZ T2 MESH (2026-12-25): etapas de GL_EXT_mesh_shader (shaderc 3.3.3 las trae). (o_-)
        TASK_SHADER(shaderc_glsl_task_shader),
        MESH_SHADER(shaderc_glsl_mesh_shader);

        private final int kind;

        ShaderKind(int kind) {
            this.kind = kind;
        }
    }

    static ByteBuffer encodeIncludeSourceName(String sourceName) {
        return memUTF8(sourceName);
    }

    private static class ShaderIncluder implements ShadercIncludeResolveI {
        @Override
        public long invoke(long user_data, long requested_source, int type, long requesting_source, long include_depth) {
            var requesting = memASCII(requesting_source);
            var requested = memASCII(requested_source);

            try {
                try (InputStream is = openShaderInclude(requested)) {
                    if(is != null) {
                        return createIncludeResult(requested, readIncludeBytes(is), user_data);
                    }
                }
            } catch (IOException e) {
                return createIncludeError(requesting, requested, e.getMessage(), user_data);
            }

            return createIncludeError(requesting, requested, "Unable to find include in registered include paths", user_data);
        }

        private static long createIncludeResult(String sourceName, byte[] content, long userData) {
            ByteBuffer sourceNameBuffer = encodeIncludeSourceName(sourceName);
            // [DELTA] 2026-10-19: TERMINADOR NUL.
            //
            // `memAlloc(content.length)` asigna EXACTAMENTE el largo del contenido y el setter
            // `.content(...)` de LWJGL VALIDA que la cadena termine en cero: recorre el buffer buscando
            // el NUL y se va del buffer => EXCEPTION_ACCESS_VIOLATION en `MemoryUtil.strlen64NT1`.
            //
            // MEDIDO (hs_err_pid23960.log, Render thread): R9 = Class
            // `org.lwjgl.util.shaderc.ShadercIncludeResult`; RDX apuntando al contenido del include
            // (`// [DELT...`); RDI = RDX + 0x2000 (el bucket de 8192 B que dio el allocator) SIN NUL
            // dentro => leyo la pagina siguiente, no mapeada.
            //
            // POR QUE ES TRAICIONERO: depende del TAMANO del archivo (bucket del allocator + que el byte
            // vecino de casualidad sea cero) => el mismo codigo funciona o crashea segun el largo del
            // include, y el sintoma no dice nada. Reprodujo identico 3 veces con el mismo tamano.
            //
            // El 0 se escribe EXPLICITO: `memAlloc` NO ceroea la memoria (eso es `memCalloc`).
            //
            // Y EL 0 QUEDA **FUERA DEL `limit`** (de ahi el `limit(...)` al final): el
            // `content_length` del struct sale del `remaining`, asi que con el NUL adentro el conteo
            // quedaria en `length + 1` y shaderc recibiria la fuente CON un NUL al final =>
            // `error: '' : unexpected token` en la ULTIMA linea de TODOS los includes (medido: light.glsl:40,
            // fog.glsl:24, wave.glsl:13 -- los tres a la vez, porque el camino es compartido).
            //
            // Con el NUL justo despues del contenido pasan las DOS cosas: el escaneo de LWJGL (que va por
            // DIRECCION, y por eso el crash original se fue del buffer) lo encuentra a un byte del final, y
            // `content_length` queda EXACTO.
            ByteBuffer contentBuffer = memAlloc(content.length + 1);
            contentBuffer.put(content);
            contentBuffer.put((byte) 0).flip();
            contentBuffer.limit(content.length);

            return ShadercIncludeResult.malloc()
                    .source_name(sourceNameBuffer)
                    .content(contentBuffer)
                    .user_data(userData)
                    .address();
        }

        private static long createIncludeError(String requesting, String requested, String reason, long userData) {
            String message = String.format("%s: Unable to include %s: %s", requesting, requested, reason);
            return createIncludeResult("", message.getBytes(StandardCharsets.UTF_8), userData);
        }
    }

    private static class ShaderReleaser implements ShadercIncludeResultReleaseI {

        @Override
        public void invoke(long user_data, long include_result) {
            if (include_result == NULL) {
                return;
            }

            ShadercIncludeResult result = ShadercIncludeResult.create(include_result);
            memFree(result.source_name());
            memFree(result.content());
            result.free();
        }
    }

    public static final class SPIRV implements NativeResource {

        private final long handle;
        private ByteBuffer bytecode;

        public SPIRV(long handle, ByteBuffer bytecode) {
            this.handle = handle;
            this.bytecode = bytecode;
        }

        public ByteBuffer bytecode() {
            return bytecode;
        }

        @Override
        public void free() {
            bytecode = null;
        }
    }
}
