// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.ferrumius;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Puente FFM API <-> Rust para Ferrumius.
 */
public class FerrumiusBridge {
    private static final Linker LINKER = Linker.nativeLinker();
    private static SymbolLookup LOOKUP;
    private static boolean loaded = false;
    private static Throwable loadError = null;

    static {
        // ROBUSTO: un fallo de carga NUNCA debe tumbar el juego. Las clases FFM
        // marcadas como preview exigen --enable-preview en el JVM del juego
        // (agregado a todos los runs en build.gradle.kts); si el native falta o
        // el flag no esta, quedamos en loaded=false y vanilla sigue funcionando.
        try {
            String osName = System.getProperty("os.name").toLowerCase();
            String libName;
            if (osName.contains("win")) {
                libName = "ferrumius.dll";
            } else if (osName.contains("mac")) {
                libName = "libferrumius.dylib";
            } else {
                libName = "libferrumius.so";
            }

            Path tempDir = Paths.get(System.getProperty("java.io.tmpdir"), "ferrumius");
            tempDir.toFile().mkdirs();
            Path libPath = tempDir.resolve(libName);

            // Siempre re-extraer (REPLACE_EXISTING): una DLL vieja en temp seria
            // stale tras recompilar Rust. Si esta bloqueada por otro proceso,
            // usar la existente como fallback.
            boolean copied = false;
            try (var is = FerrumiusBridge.class.getResourceAsStream("/natives/" + libName)) {
                if (is != null) {
                    java.nio.file.Files.copy(is, libPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    copied = true;
                }
            } catch (java.io.IOException locked) {
                // Otro proceso (ej. servidor de test) tiene la DLL cargada: seguimos
                // con la copia existente si hay.
                if (!libPath.toFile().exists()) {
                    throw locked;
                }
            }

            if (!libPath.toFile().exists()) {
                throw new java.io.FileNotFoundException(
                    "Ferrumius native no encontrado (recurso /natives/" + libName + " ni en " + libPath + ")");
            }

            System.load(libPath.toAbsolutePath().toString());
            LOOKUP = SymbolLookup.loaderLookup();
            loaded = true;
        } catch (Throwable t) {
            // covering Error (UnsatisfiedLinkError/NoClassDefFoundError por falta
            // de --enable-preview) ademas de Exception.
            loaded = false;
            loadError = t;
        }
    }

    public static void loadLibrary() {
        if (!loaded) {
            throw new RuntimeException("Ferrumius native library not loaded", loadError);
        }
    }

    public static boolean isLoaded() {
        return loaded;
    }

    public static String hello() {
        try {
            MethodHandle hello = LINKER.downcallHandle(
                LOOKUP.find("hello").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS)
            );

            // Java 21: el ADDRESS de retorno trae segmento size=0; hay que
            // reinterpretarlo para poder leer el C string (verificado en sondeo).
            MemorySegment ptr = (MemorySegment) hello.invoke();
            String value = ptr.reinterpret(256).getUtf8String(0);
            // hello() allocó con CString::into_raw -> liberar via free_string
            freeString(ptr);
            return value;
        } catch (Throwable e) {
            throw new RuntimeException("Failed to call hello()", e);
        }
    }

    public static String version() {
        try {
            MethodHandle version = LINKER.downcallHandle(
                LOOKUP.find("version").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS)
            );

            // Java 21: ADDRESS de retorno = segmento size=0 -> reinterpret (sondeo).
            MemorySegment ptr = (MemorySegment) version.invoke();
            String value = ptr.reinterpret(64).getUtf8String(0);
            freeString(ptr);
            return value;
        } catch (Throwable e) {
            throw new RuntimeException("Failed to call version()", e);
        }
    }

    public static void freeString(MemorySegment segment) {
        if (segment != null && !segment.equals(MemorySegment.NULL)) {
            try {
                MethodHandle free = LINKER.downcallHandle(
                    LOOKUP.find("free_string").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)
                );
                free.invoke(segment);
            } catch (Throwable e) {
                throw new RuntimeException("Failed to free string", e);
            }
        }
    }

    public static boolean evaluateChunk() {
        if (!FerrumiusConfig.ENABLED) {
            return false;
        }
        try {
            return false;
        } catch (Exception e) {
            FerrumiusConfig.ENABLED = false;
            return false;
        }
    }
}
