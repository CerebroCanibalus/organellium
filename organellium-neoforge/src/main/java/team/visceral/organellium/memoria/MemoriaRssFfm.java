// [DELTA] MEMORIA (2026-12-10) - RSS EN WINDOWS CON FFM (PREVIEW en release 21).
//
// ESTA CLASE USA `java.lang.foreign`, que en Java 21 es PREVIEW: el JVM se niega a definirla sin
// `--enable-preview` (el jugador no lo lleva). NADIE la toca directamente: `MemoriaRss` pregunta
// primero con `PreviewFfm.disponible(...)` y solo entonces llama. Es el mismo patron que
// `FerrumiusFFM`/`Ribosome` y la razon del crash del 03-12. (x_x)
//
// COMO: `GetProcessMemoryInfo` de kernel32/psapi llena un `PROCESS_MEMORY_COUNTERS` (x64: DWORD cb,
// DWORD PageFaultCount, y ocho SIZE_T; WorkingSetSize va en el offset 16). Se pide el handle del
// proceso actual con `GetCurrentProcess`, que NO es el pid. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.SymbolLookup;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.Locale;

/**
 * [DELTA] MEMORIA (2026-12-10) RSS por FFM. No cargar sin comprobar antes que el JVM la admite. (x_x)
 */
final class MemoriaRssFfm {

    /** Los bytes de `PROCESS_MEMORY_COUNTERS` en x64: 4 + 4 + 8 * 8. (o_-) */
    private static final int CONTADORES = 72;
    /** Offset de `WorkingSetSize` dentro de la estructura. (o_-) */
    private static final int OFFSET_WORKING_SET = 16;

    private static final Linker LINKER = Linker.nativeLinker();
    private static final MethodHandle PROCESO_ACTUAL;
    private static final MethodHandle INFO_MEMORIA;

    static {
        SymbolLookup kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global());
        PROCESO_ACTUAL = LINKER.downcallHandle(kernel32.find("GetCurrentProcess").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.ADDRESS));
        INFO_MEMORIA = LINKER.downcallHandle(kernel32.find("K32GetProcessMemoryInfo").orElseThrow(),
                FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS,
                        ValueLayout.ADDRESS, ValueLayout.JAVA_INT));
    }

    private MemoriaRssFfm() {
    }

    /** Bytes residentes del proceso actual, o -1 si falla o no es Windows. (o_-) */
    static long leer() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("win")) {
            return -1L;   // linux ya lo resuelve `MemoriaRss` sin FFM (o_-)
        }
        return leerWindows();
    }

    private static long leerWindows() {
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment contadores = arena.allocate(CONTADORES);
            contadores.set(ValueLayout.JAVA_INT, 0, CONTADORES);   // cb (x_x)
            MemorySegment proceso = (MemorySegment) PROCESO_ACTUAL.invokeExact();
            int ok = (int) INFO_MEMORIA.invokeExact(proceso, contadores, CONTADORES);
            if (ok == 0) {
                return -1L;
            }
            return contadores.get(ValueLayout.JAVA_LONG, OFFSET_WORKING_SET);
        } catch (Throwable t) {
            return -1L;   // un medidor roto se declara, no tumba el juego (x_x)
        }
    }
}
