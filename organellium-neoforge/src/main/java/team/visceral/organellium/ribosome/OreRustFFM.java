// [DELTA] Ribosoma Fase 1 (ADR 0011): bindings FFM de ribosome_ore_do_place.
package team.visceral.organellium.ribosome;

import java.lang.foreign.AddressLayout;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import team.visceral.organellium.ferrumius.FerrumiusFFM;

/**
 * Downcall de {@code ribosome_ore_do_place} + upcall de lectura de estados.
 * Reusa la libreria nativa de Ferrumius (mismo DLL, mismo loader).
 *
 * <p>El upcall no lleva ctx (patron Ferrumius): el {@link OreReader} activo
 * vive en un ThreadLocal fijado por {@link OreRustBridge} durante el invoke
 * (features corren en el hilo que llama a doPlace; con el motor, cada worker
 * tiene el suyo).
 */
public final class OreRustFFM {

    private OreRustFFM() {}

    private static final Linker LINKER = Linker.nativeLinker();
    private static MethodHandle ORE_DO_PLACE;
    private static MemorySegment READ_STUB;
    private static Throwable LOAD_ERROR;

    /** Lector de candidatos: bulk vivo en Java (seccion + block id). */
    public interface OreReader {
        /** out[i] = block id o -1 (seccion null/fuera); 0 ok, <0 error. */
        int read(int count, MemorySegment pos, MemorySegment out);
    }

    private static final ThreadLocal<OreReader> READER = new ThreadLocal<>();

    static {
        try {
            FerrumiusFFM.loadLibrary();
            SymbolLookup lookup = SymbolLookup.loaderLookup();
            ORE_DO_PLACE = LINKER.downcallHandle(
                    lookup.find("ribosome_ore_do_place").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT,   // node_count
                        ValueLayout.ADDRESS,    // nodes (f64 * n * 4)
                        ValueLayout.JAVA_INT,   // min_x
                        ValueLayout.JAVA_INT,   // min_y
                        ValueLayout.JAVA_INT,   // min_z
                        ValueLayout.JAVA_INT,   // ext_x (j1)
                        ValueLayout.JAVA_INT,   // ext_h (k1)
                        ValueLayout.JAVA_INT,   // center_cx
                        ValueLayout.JAVA_INT,   // center_cz
                        ValueLayout.JAVA_INT,   // write_radius
                        ValueLayout.JAVA_INT,   // y_min
                        ValueLayout.JAVA_INT,   // y_max
                        ValueLayout.JAVA_INT,   // upgrading
                        ValueLayout.JAVA_INT,   // gen_y_min
                        ValueLayout.JAVA_INT,   // gen_y_max
                        ValueLayout.JAVA_INT,   // target_count
                        ValueLayout.ADDRESS,    // tag_tables (*const *const u64)
                        ValueLayout.JAVA_INT,   // block_count
                        ValueLayout.ADDRESS,    // read_states fn ptr
                        ValueLayout.ADDRESS,    // out_writes (i32 * cap * 4)
                        ValueLayout.JAVA_INT)); // out_cap
            READ_STUB = LINKER.upcallStub(
                    MethodHandles.lookup().findStatic(OreRustFFM.class, "readStatesUpcall",
                        MethodType.methodType(int.class, int.class,
                            MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT,
                        ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    java.lang.foreign.Arena.global());
        } catch (Throwable t) {
            LOAD_ERROR = t;
            ORE_DO_PLACE = null;
            READ_STUB = MemorySegment.NULL;
        }
    }

    public static boolean isAvailable() {
        return ORE_DO_PLACE != null;
    }

    public static Throwable loadError() {
        return LOAD_ERROR;
    }

    /** Llamado desde Rust para leer los estados de los candidatos. */
    private static int readStatesUpcall(int count, MemorySegment pos, MemorySegment out) {
        OreReader r = READER.get();
        if (r == null || count < 0) {
            return -1;
        }
        try {
            // Gotcha FFM: los punteros que llegan a un upcall son segmentos de
            // LONGITUD CERO - hay que reinterpretarlos con el tamano real o
            // cada .get() lanza IndexOutOfBoundsException (= -1 -> fallback
            // con RNG corrido -> terreno divergente).
            MemorySegment p = pos.reinterpret((long) count * 3 * Integer.BYTES);
            MemorySegment o = out.reinterpret((long) count * Integer.BYTES);
            return r.read(count, p, o);
        } catch (Throwable t) {
            return -1;
        }
    }

    /** Invoca el doPlace de Rust. Segmentos nativos; lectores via ThreadLocal. */
    public static int oreDoPlace(
            int nodeCount,
            MemorySegment nodes,
            int minX, int minY, int minZ,
            int extX, int extH,
            int centerX, int centerZ, int writeRadius,
            int yMin, int yMax,
            boolean upgrading, int genYMin, int genYMax,
            MemorySegment tagTablesPtrs, int targetCount, int blockCount,
            OreReader reader,
            MemorySegment outWrites, int outCap) throws Throwable {
        READER.set(reader);
        try {
            return (int) ORE_DO_PLACE.invoke(
                    nodeCount, nodes,
                    minX, minY, minZ, extX, extH,
                    centerX, centerZ, writeRadius,
                    yMin, yMax, upgrading ? 1 : 0, genYMin, genYMax,
                    targetCount, tagTablesPtrs, blockCount,
                    READ_STUB, outWrites, outCap);
        } finally {
            READER.remove();
        }
    }
}
