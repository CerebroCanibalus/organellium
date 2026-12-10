// [DELTA] MEMORIA (2026-12-10) - LA RAM RESIDENTE DEL PROCESO (RSS), SIN INVENTARLA.
//
// POR QUE RSS Y NO "MEMORIA USADA DEL JVM": la suma de heap + nonheap + directos NO es lo que el
// sistema operativo le cobra al proceso. Quedan pilas de hilos, codigo JIT, memoria del driver de
// Vulkan, arenas nativas, jemalloc, y la basura que el GC aun no devolvio. RSS es el numero que ve
// el Administrador de tareas y el que decide si el juego cabe en una PC mala; el resto se mide para
// ATRIBUIRLO. (o_-)
//
// COMO: en Linux se lee `/proc/self/status` (VmRSS, exacto y sin flags). En Windows hace falta una
// llamada nativa y esa vive en `MemoriaRssFfm`, que SOLO se toca si el JVM puede definirla: con
// release 21 la API FFM es preview y un jugador sin `--enable-preview` no la carga (mismo patron que
// `PreviewFfm`, docs 03-12). Si no se puede, se responde -1 y el informe lo dice con `?`. (x_x)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import team.visceral.organellium.common.util.PreviewFfm;

/**
 * [DELTA] MEMORIA (2026-12-10) RSS del proceso, o -1 si esta plataforma/JVM no lo permite. (o_-)
 */
public final class MemoriaRss {

    /** La clase FFM (no se toca si el JVM no la puede definir). (o_-) */
    static final String FFM = "team.visceral.organellium.memoria.MemoriaRssFfm";

    private MemoriaRss() {
    }

    /** Bytes residentes del proceso, o -1 si no se puede medir. (o_-) */
    public static long leer() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("linux")) {
            return leerProc();
        }
        if (!PreviewFfm.disponible(FFM)) {
            return -1L;
        }
        return MemoriaRssFfm.leer();
    }

    /** Linux: VmRSS de `/proc/self/status`, en bytes. (o_-) */
    static long leerProc() {
        try {
            String texto = Files.readString(Path.of("/proc/self/status"), StandardCharsets.UTF_8);
            return rssDesdeEstado(texto);
        } catch (IOException | RuntimeException e) {
            return -1L;
        }
    }

    /**
     * La linea `VmRSS:   123456 kB` del status de Linux, en bytes. Es pura para poder fijarla con
     * un texto conocido. (o_-)
     */
    static long rssDesdeEstado(String texto) {
        for (String linea : texto.split("\n")) {
            if (!linea.startsWith("VmRSS:")) {
                continue;
            }
            String[] partes = linea.substring("VmRSS:".length()).trim().split("\\s+");
            if (partes.length == 0) {
                return -1L;
            }
            try {
                return Long.parseLong(partes[0]) * 1024L;   // kB -> B (o_-)
            } catch (NumberFormatException e) {
                return -1L;
            }
        }
        return -1L;
    }
}
