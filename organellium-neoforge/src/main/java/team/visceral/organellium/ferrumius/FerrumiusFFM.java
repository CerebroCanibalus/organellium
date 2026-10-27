// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.ferrumius;

import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Bindings FFM API para Ferrumius.
 *
 * <p>Fase 9b-G (contrato v2): upcalls LazyY. Vanilla resuelve biome,
 * temperature y el random del gradiente <b>por posicion</b> en
 * {@code SurfaceRules.Context.updateY} con {@code Suppliers.memoize}; un eager
 * array por posicion costaria decenas de ms/chunk. En su lugar Rust llama de
 * vuelta a Java SOLO donde una condicion evalua (la misma pereza que vanilla):
 * {@link SurfaceContextProvider} inyectado por el mixin en {@code buildSurface}
 * (G2) o por tests.</p>
 */
public class FerrumiusFFM {
    private static final Linker LINKER = Linker.nativeLinker();
    private static SymbolLookup LOOKUP;
    private static boolean loaded = false;
    private static Throwable loadError = null;

    private static MethodHandle compileRulesHandle;
    private static MethodHandle evaluateChunkHandle;
    private static MethodHandle evaluateChunkBatchHandle;
    private static MethodHandle freeCompiledRulesHandle;
    private static MethodHandle gradientCountHandle;
    private static MethodHandle gradientNameAtHandle;
    private static MethodHandle blockCountHandle;
    private static MethodHandle blockNameAtHandle;
    private static MethodHandle blockPropsAtHandle;
    private static MethodHandle noiseCountHandle;
    private static MethodHandle noiseNameAtHandle;

    /**
     * Proveedor de datos LazyY por posicion (coordenadas ABSOLUTAS del mundo).
     * Implementado por el mixin de buildSurface en G2; los tests lo instalan
     * directo. {@code null} = los checks caen a los campos por columna (Fase 9).
     */
    public interface SurfaceContextProvider {
        /** packed: biome registry id (bits 0-15) | coldEnoughToSnow u8 (bits 16-23). */
        long columnContext(int x, int y, int z);

        /** {@code PositionalRandomFactory.at(x,y,z).nextFloat()} para gradient_id. */
        float gradientRandom(int x, int y, int z, int gradientId);
    }

    private static volatile SurfaceContextProvider surfaceContextProvider;

    /**
     * G2/test: inyecta (o con null, retira) el proveedor LazyY.
     *
     * <p>ThreadLocal (no global): con motor ON buildSurface corre en VARIOS
     * workers y cada uno instala SU contexto para los upcalls de su chunk; un
     * volatile global los pisaria entre si.</p>
     */
    public static void setSurfaceContextProvider(SurfaceContextProvider provider) {
        if (provider == null) {
            SURFACE_CONTEXT.remove();
        } else {
            SURFACE_CONTEXT.set(provider);
        }
    }

    private static final ThreadLocal<SurfaceContextProvider> SURFACE_CONTEXT = new ThreadLocal<>();

    /** Destino de los upcalls FFM (se registra una vez; requiere --enable-preview). */
    private static long columnContextUpcall(int x, int y, int z) {
        SurfaceContextProvider p = SURFACE_CONTEXT.get();
        return p == null ? 0L : p.columnContext(x, y, z);
    }

    private static float gradientRandomUpcall(int x, int y, int z, int gradientId) {
        SurfaceContextProvider p = SURFACE_CONTEXT.get();
        // 1.0 sin proveedor: la rama media del gradiente nunca matchea (conservador).
        return p == null ? 1.0f : p.gradientRandom(x, y, z, gradientId);
    }

    /** Stubs de upcall: creados una vez sobre el Arena global (nulos si FFM falla). */
    private static final class UpcallStubs {
        static final MemorySegment COLUMN;
        static final MemorySegment GRADIENT;

        static {
            MemorySegment col = MemorySegment.NULL;
            MemorySegment grad = MemorySegment.NULL;
            try {
                col = LINKER.upcallStub(
                    MethodHandles.lookup().findStatic(FerrumiusFFM.class, "columnContextUpcall",
                        MethodType.methodType(long.class, int.class, int.class, int.class)),
                    FunctionDescriptor.of(ValueLayout.JAVA_LONG,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    Arena.global());
                grad = LINKER.upcallStub(
                    MethodHandles.lookup().findStatic(FerrumiusFFM.class, "gradientRandomUpcall",
                        MethodType.methodType(float.class, int.class, int.class, int.class, int.class)),
                    FunctionDescriptor.of(ValueLayout.JAVA_FLOAT,
                        ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT),
                    Arena.global());
            } catch (Throwable ignored) {
                // sin preview/native: quedan nulos -> Rust cae al contrato Fase 9
            }
            COLUMN = col;
            GRADIENT = grad;
        }
    }

    static {
        // ROBUSTO: ⊘tumba el juego si el native falta (ver FerrumiusBridge).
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
            // usar la existente como fallback. (Mismo patron que FerrumiusBridge.)
            try (var is = FerrumiusFFM.class.getResourceAsStream("/natives/" + libName)) {
                if (is != null) {
                    java.nio.file.Files.copy(is, libPath, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (java.io.IOException locked) {
                if (!libPath.toFile().exists()) {
                    throw locked;
                }
            }

            if (!libPath.toFile().exists()) {
                throw new java.io.FileNotFoundException(
                    "Ferrumius native no encontrado: /natives/" + libName);
            }

            System.load(libPath.toAbsolutePath().toString());
            LOOKUP = SymbolLookup.loaderLookup();

            compileRulesHandle = LINKER.downcallHandle(
                LOOKUP.find("compile_rules").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            );

            evaluateChunkHandle = LINKER.downcallHandle(
                LOOKUP.find("evaluate_chunk").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS)
            );

            evaluateChunkBatchHandle = LINKER.downcallHandle(
                LOOKUP.find("evaluate_chunk_batch").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT,
                    ValueLayout.JAVA_LONG,   // handle
                    ValueLayout.ADDRESS,     // columns (256 * ColumnData)
                    ValueLayout.ADDRESS,     // noise (noise_count * 256 f64)
                    ValueLayout.JAVA_INT,    // noise_count
                    ValueLayout.ADDRESS,     // heights (256 i16)
                    ValueLayout.ADDRESS,     // chunk_data (98304 u8)
                    ValueLayout.ADDRESS,     // block_flags (256 u8)
                    ValueLayout.ADDRESS,     // result (98304 u8)
                    ValueLayout.JAVA_INT,    // chunk_min_x (Fase 9b-G)
                    ValueLayout.JAVA_INT,    // chunk_min_z (Fase 9b-G)
                    ValueLayout.ADDRESS,     // column_context_fn upcall (NULL = Fase 9)
                    ValueLayout.ADDRESS)     // gradient_random_fn upcall (NULL = Fase 9)
            );

            gradientCountHandle = LINKER.downcallHandle(
                LOOKUP.find("gradient_count").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
            );

            gradientNameAtHandle = LINKER.downcallHandle(
                LOOKUP.find("gradient_name_at").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
            );

            // Fase 9b-G: tablas de salida/ruido (Java -> BlockState/NormalNoise)
            blockCountHandle = LINKER.downcallHandle(
                LOOKUP.find("block_count").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
            );
            blockNameAtHandle = LINKER.downcallHandle(
                LOOKUP.find("block_name_at").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
            );
            blockPropsAtHandle = LINKER.downcallHandle(
                LOOKUP.find("block_props_at").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
            );
            noiseCountHandle = LINKER.downcallHandle(
                LOOKUP.find("noise_count").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_LONG)
            );
            noiseNameAtHandle = LINKER.downcallHandle(
                LOOKUP.find("noise_name_at").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_INT)
            );

            freeCompiledRulesHandle = LINKER.downcallHandle(
                LOOKUP.find("free_compiled_rules").orElseThrow(),
                FunctionDescriptor.ofVoid(ValueLayout.JAVA_LONG)
            );

            loaded = true;
        } catch (Throwable t) {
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

    /**
     * Compila reglas (modo interno: ids de bioma asignados por Rust - Fase 9).
     * Equivalente a {@code compileRules(json, null)}.
     */
    public static long compileRules(String ruleSourceJson) {
        return compileRules(ruleSourceJson, null);
    }

    /**
     * Fase 9b-G: compila con el mapa de biomas de MC
     * ({@code {"minecraft:plains": registryId, ...}}). Las condiciones
     * {@code biome_is} usan ESOS ids (el upcall devuelve registry id directo);
     * un bioma ausente del mapa invalida -> retorno 0 (caller cae a vanilla).
     *
     * @param biomeMapJson mapa nombre->registry id o null (modo interno)
     * @return handle o 0 si falla
     */
    public static long compileRules(String ruleSourceJson, String biomeMapJson) {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment jsonSegment = arena.allocateUtf8String(ruleSourceJson);
            MemorySegment mapSegment = biomeMapJson != null
                ? arena.allocateUtf8String(biomeMapJson)
                : MemorySegment.NULL;
            return (long) compileRulesHandle.invoke(jsonSegment, mapSegment);
        } catch (Throwable e) {
            throw new RuntimeException("Failed to compile rules", e);
        }
    }

    /**
     * Fase 9b-G: numero de gradientes del programa (index = gradient_id con el
     * que Java recibe gradientRandom en {@link SurfaceContextProvider}).
     */
    public static int gradientCount(long handle) {
        try {
            return (int) gradientCountHandle.invoke(handle);
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query gradient_count", e);
        }
    }

    /**
     * Fase 9b-G: nombre del gradiente i ("minecraft:bedrock_floor", ...) o null
     * si handle invalido / fuera de rango. Java resuelve el
     * {@code PositionalRandomFactory} de RandomState con este nombre.
     */
    public static String gradientName(long handle, int index) {
        try {
            return readCString((MemorySegment) gradientNameAtHandle.invoke(handle, index));
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query gradient name", e);
        }
    }

    /** Fase 9b-G: numero de bloques de salida (0..count-1 = block_id del out[]). */
    public static int blockCount(long handle) {
        try {
            return (int) blockCountHandle.invoke(handle);
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query block_count", e);
        }
    }

    /** Fase 9b-G: nombre del bloque i ("minecraft:stone") o null si OOB. */
    public static String blockName(long handle, int index) {
        try {
            return readCString((MemorySegment) blockNameAtHandle.invoke(handle, index));
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query block name", e);
        }
    }

    /**
     * Fase 9b-G: Properties del bloque i como `k=v,k=v` ("" si el estado no
     * tiene) o null si OOB. (11 result_state del overworld real usan Properties.)
     */
    public static String blockProps(long handle, int index) {
        try {
            return readCString((MemorySegment) blockPropsAtHandle.invoke(handle, index));
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query block props", e);
        }
    }

    /** Fase 9b-G: numero de noises de la regla (filas de noiseBuf). */
    public static int noiseCount(long handle) {
        try {
            return (int) noiseCountHandle.invoke(handle);
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query noise_count", e);
        }
    }

    /** Fase 9b-G: nombre del noise i ("minecraft:temperature") o null si OOB. */
    public static String noiseName(long handle, int index) {
        try {
            return readCString((MemorySegment) noiseNameAtHandle.invoke(handle, index));
        } catch (Throwable e) {
            throw new RuntimeException("Failed to query noise name", e);
        }
    }

    /** C string sin longitud conocida: ventana fija 256 y lectura byte a byte. */
    private static String readCString(MemorySegment ptr) {
        if (ptr == null || ptr.equals(MemorySegment.NULL)) {
            return null;
        }
        MemorySegment win = ptr.reinterpret(256);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            byte b = win.get(ValueLayout.JAVA_BYTE, i);
            if (b == 0) {
                break;
            }
            sb.append((char) (b & 0xFF));
        }
        return sb.toString();
    }

    public static int evaluateChunk(
        long compiledRulesHandle,
        ByteBuffer chunkData,
        ByteBuffer noiseData,
        ByteBuffer biomeData
    ) {
        // Fase 8: delega en el camino optimizado (sin Arena por llamada, sin
        // alloc de 196KB de result que hacia este overload antes).
        byte[] out = new byte[1];
        return evaluateChunk(compiledRulesHandle, chunkData, noiseData, biomeData, out);
    }

    /**
     * Evalua y extrae el block_id resultante (Rust escribe 1 byte en result_data,
     * ver lib.rs: {@code *result_data = block_id as u8}).
     *
     * @param out[0] block_id si rc == 1; intacto si rc == 0 (sin match)
     * @return 1 si alguna regla matcheo, 0 si ninguna
     */
    public static int evaluateChunk(
        long compiledRulesHandle,
        ByteBuffer chunkData,
        ByteBuffer noiseData,
        ByteBuffer biomeData,
        byte[] out
    ) {
        if (out == null || out.length < 1) {
            throw new IllegalArgumentException("out[] necesita >= 1 byte");
        }
        try {
            // Fase 8 (data path): SIN Arena por llamada.
            //  - Buffers directos -> MemorySegment.ofBuffer (zero-copy, ya son nativos).
            //  - Buffers heap -> scratch persistente por thread (alloc una sola vez).
            //  - Result -> segmento persistente de 8 bytes.
            // Antes: Arena.ofConfined + alloc/zero/copy de ~101KB por llamada = 12.7us
            // de puro overhead (medido: floor == arbol completo). Ver ADR 0009 Fase 8.
            Scratch s = SCRATCH.get();
            MemorySegment chunkSeg = wrap(chunkData, s.chunk(), s, 0);
            MemorySegment noiseSeg = wrap(noiseData, s.noise(), s, 1);
            MemorySegment biomeSeg = wrap(biomeData, s.biome(), s, 2);
            MemorySegment resultSeg = s.result();

            int rc = (int) evaluateChunkHandle.invoke(
                compiledRulesHandle,
                chunkSeg,
                noiseSeg,
                biomeSeg,
                resultSeg
            );
            if (rc == 1) {
                out[0] = resultSeg.get(ValueLayout.JAVA_BYTE, 0);
            }
            return rc;
        } catch (Throwable e) {
            throw new RuntimeException("Failed to evaluate chunk", e);
        }
    }

    /**
     * Evalua un chunk COMPLETO replicando el escaneo vanilla de buildSurface
     * (Fase 9): Rust calcula stoneDepthAbove/Below/waterHeight y evalua solo
     * donde el bloque es defaultBlock. Sin upcalls (contrato Fase 9).
     *
     * @see #evaluateChunkBatchWithUpcalls
     */
    public static int evaluateChunkBatch(
        long compiledRulesHandle,
        ByteBuffer columnsBuf,
        ByteBuffer noiseBuf,
        int noiseCount,
        ByteBuffer heightsBuf,
        ByteBuffer chunkBuf,
        ByteBuffer flagsBuf,
        byte[] out
    ) {
        return evaluateChunkBatchCore(compiledRulesHandle, 0, 0, false,
            columnsBuf, noiseBuf, noiseCount, heightsBuf, chunkBuf, flagsBuf, out);
    }

    /**
     * Fase 9b-G: batch con upcalls LazyY y origen del chunk (contrato v2).
     * Con {@link SurfaceContextProvider} instalado, biome/temperature usan la
     * posicion ABSOLUTA (chunkMinX/minZ + local) y el gradiente su
     * {@code PositionalRandomFactory} - la misma semantica perezosa que vanilla.
     *
     * @param chunkMinX minBlockX del chunk (abs = min + local)
     * @param chunkMinZ minBlockZ del chunk
     * @return posiciones con match, -1 en error de argumentos
     */
    public static int evaluateChunkBatchWithUpcalls(
        long compiledRulesHandle,
        int chunkMinX,
        int chunkMinZ,
        ByteBuffer columnsBuf,
        ByteBuffer noiseBuf,
        int noiseCount,
        ByteBuffer heightsBuf,
        ByteBuffer chunkBuf,
        ByteBuffer flagsBuf,
        byte[] out
    ) {
        return evaluateChunkBatchCore(compiledRulesHandle, chunkMinX, chunkMinZ, true,
            columnsBuf, noiseBuf, noiseCount, heightsBuf, chunkBuf, flagsBuf, out);
    }

    private static int evaluateChunkBatchCore(
        long compiledRulesHandle,
        int chunkMinX,
        int chunkMinZ,
        boolean withUpcalls,
        ByteBuffer columnsBuf,
        ByteBuffer noiseBuf,
        int noiseCount,
        ByteBuffer heightsBuf,
        ByteBuffer chunkBuf,
        ByteBuffer flagsBuf,
        byte[] out
    ) {
        if (out == null || out.length < CHUNK_ELEMENTS) {
            throw new IllegalArgumentException("out[] necesita >= " + CHUNK_ELEMENTS + " bytes");
        }
        if (columnsBuf == null || heightsBuf == null || chunkBuf == null || flagsBuf == null) {
            throw new IllegalArgumentException("buffers de columna/chunk/heights/flags obligatorios");
        }
        if (noiseCount > 0 && noiseBuf == null) {
            throw new IllegalArgumentException("noiseBuf obligatorio si noiseCount > 0");
        }
        try {
            MemorySegment columnsSeg = MemorySegment.ofBuffer(columnsBuf);
            MemorySegment heightsSeg = MemorySegment.ofBuffer(heightsBuf);
            MemorySegment chunkSeg = MemorySegment.ofBuffer(chunkBuf);
            MemorySegment flagsSeg = MemorySegment.ofBuffer(flagsBuf);
            MemorySegment noiseSeg = noiseBuf != null ? MemorySegment.ofBuffer(noiseBuf) : MemorySegment.NULL;
            MemorySegment colCtxSeg = withUpcalls ? UpcallStubs.COLUMN : MemorySegment.NULL;
            MemorySegment gradSeg = withUpcalls ? UpcallStubs.GRADIENT : MemorySegment.NULL;
            Scratch s = SCRATCH.get();
            MemorySegment resultSeg = s.resultBatch(CHUNK_ELEMENTS);

            int matched = (int) evaluateChunkBatchHandle.invoke(
                compiledRulesHandle,
                columnsSeg,
                noiseSeg,
                noiseCount,
                heightsSeg,
                chunkSeg,
                flagsSeg,
                resultSeg,
                chunkMinX,
                chunkMinZ,
                colCtxSeg,
                gradSeg
            );
            if (matched >= 0) {
                resultSeg.asByteBuffer().get(0, out, 0, CHUNK_ELEMENTS);
            }
            return matched;
        } catch (Throwable e) {
            throw new RuntimeException("Failed to evaluate chunk batch", e);
        }
    }

    /** Tamano en bytes de ColumnData (repr(C) Rust: 24 bytes). */
    public static final int COLUMN_DATA_SIZE = 24;

    /** Elementos (block ids) por chunk FFI: 16*16*384. */
    public static final int CHUNK_ELEMENTS = 16 * 16 * 384;

    /** Flags por block_id (debe coincidir con runtime::block_flags en Rust). */
    public static final int FLAG_AIR = 1;
    public static final int FLAG_FLUID = 2;
    public static final int FLAG_DEFAULT = 4;

    /**
     * Envuelve un ByteBuffer como segmento nativo. Direct -> zero-copy via ofBuffer.
     * Heap -> copia al scratch persistente del thread (crece bajo demanda).
     */
    private static MemorySegment wrap(ByteBuffer buf, MemorySegment scratch, Scratch s, int slot) {
        if (buf.isDirect()) {
            return MemorySegment.ofBuffer(buf);
        }
        int needed = buf.remaining();
        if (scratch == null || scratch.byteSize() < needed) {
            scratch = s.grow(slot, needed);
        }
        scratch.asByteBuffer().clear().limit(needed);
        scratch.asByteBuffer().put(buf.duplicate());
        return scratch;
    }

    /** Scratch por thread: segmentos persistentes sobre un Arena global (alloc unico). */
    private static final class Scratch {
        private final java.util.concurrent.atomic.AtomicReferenceArray<MemorySegment> segs =
            new java.util.concurrent.atomic.AtomicReferenceArray<>(5);

        MemorySegment chunk() { return segs.get(0); }
        MemorySegment noise() { return segs.get(1); }
        MemorySegment biome() { return segs.get(2); }
        MemorySegment result() {
            MemorySegment r = segs.get(3);
            if (r == null) {
                r = GLOBAL_ARENA.allocate(8);
                segs.set(3, r);
            }
            return r;
        }

        /** Resultado batch (98304 bytes) en el slot 4; crece bajo demanda. */
        MemorySegment resultBatch(long size) {
            MemorySegment r = segs.get(4);
            if (r == null || r.byteSize() < size) {
                r = GLOBAL_ARENA.allocate(size);
                segs.set(4, r);
            }
            return r;
        }

        MemorySegment grow(int slot, long size) {
            MemorySegment fresh = GLOBAL_ARENA.allocate(size);
            segs.set(slot, fresh);
            return fresh;
        }
    }

    private static final Arena GLOBAL_ARENA = Arena.global();
    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    public static void freeCompiledRules(long compiledRulesHandle) {
        try {
            freeCompiledRulesHandle.invoke(compiledRulesHandle);
        } catch (Throwable e) {
            throw new RuntimeException("Failed to free compiled rules", e);
        }
    }
}
