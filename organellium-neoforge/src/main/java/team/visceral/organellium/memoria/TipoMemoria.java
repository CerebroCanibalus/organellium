// [DELTA] MEMORIA (2026-12-10) - LOS TIPOS DE RAM QUE SE MIDEN POR SEPARADO.
//
// POR QUE NO HAY UN SOLO "RAM USADA": el numero que decide una optimizacion cambia segun el tipo.
// El heap de Java lo mueve el GC (se puede reclamar), la memoria DIRECTA y la NATIVA no (hay que
// liberarlas a mano), la de GPU es otro banco con su propio presupuesto y su propia muerte. Sumarlas
// en un solo numero esconde justo lo que se quiere arreglar. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

/**
 * [DELTA] MEMORIA (2026-12-10) De que banco sale una memoria. (o_-)
 */
public enum TipoMemoria {

    /** Heap de Java gestionado por el GC. (o_-) */
    HEAP("heap"),
    /** Fuera del heap pero del JVM: metaspace, code cache, espacio de clases. (o_-) */
    NONHEAP("nonheap"),
    /** {@link java.nio.ByteBuffer} directos (`BufferPoolMXBean`). (o_-) */
    DIRECT("direct"),
    /** Memoria mapeada a fichero (`BufferPoolMXBean`). (o_-) */
    MAPPED("mapped"),
    /** Nativa del proceso fuera del JVM (RSS). (o_-) */
    NATIVA("nativa"),
    /** VRAM del device (Vulkan, VMA). (o_-) */
    GPU("gpu"),
    /** Memoria de host que VMA reserva para subidas (visibles al CPU). (o_-) */
    HOST_GPU("host-gpu"),
    /** Cualquier otra cosa que un sumidero quiera declarar. (o_-) */
    OTRA("otra");

    private final String etiqueta;

    TipoMemoria(String etiqueta) {
        this.etiqueta = etiqueta;
    }

    /** El nombre corto que sale en el log. (o_-) */
    public String etiqueta() {
        return etiqueta;
    }
}
