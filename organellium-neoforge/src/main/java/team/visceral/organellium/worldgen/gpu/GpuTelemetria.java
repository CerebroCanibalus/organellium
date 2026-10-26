// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-10-26) TELEMETRIA DE VRAM Y DE TRANSFERENCIAS.
 *
 * <p>POR QUE EXISTE: hasta hoy no sabiamos **cuanta VRAM** ocupa el coral, **cuanto se mueve** por
 * PCIe ni **cuantas** lecturas hacemos. Sin eso, cualquier discusion sobre "el readback es el
 * cuello" es opinion. Medido con `ReadbackBenchTest`: una transferencia de 1,05 MB son 0,28 ms;
 * lo que dolia era **quien espera**, no cuanto tarda.
 *
 * <p>QUE CUENTA:
 * <ul>
 *   <li><b>VRAM viva</b>: bytes de buffers creados menos liberados. {@code pico} es el maximo
 *       visto (lo que hay que comparar con la VRAM de la tarjeta).</li>
 *   <li><b>Subidas</b> (host -> device): kernels, tablas, lattice.</li>
 *   <li><b>Bajadas</b> (device -> host): los readbacks. <b>Aqui esta el numero que importa</b>:
 *       si las bajadas superan a las subidas, estamos leyendo de mas.</li>
 *   <li><b>Nº de lecturas</b> y su <b>latencia media</b> (para ver si alguna se dispara).</li>
 * </ul>
 *
 * <p>NO cuenta: la VRAM del renderer (Vulkan) ni la del driver. Es **nuestro** uso.
 */
public final class GpuTelemetria {

    private static final AtomicLong VRAM = new AtomicLong();
    private static final AtomicLong VRAM_PICO = new AtomicLong();
    private static final AtomicLong SUBIDO = new AtomicLong();
    private static final AtomicLong BAJADO = new AtomicLong();
    private static final AtomicLong LECTURAS = new AtomicLong();
    private static final AtomicLong LECTURAS_NS = new AtomicLong();
    private static final AtomicLong ESCRITURAS = new AtomicLong();

    private GpuTelemetria() {
    }

    /** Un buffer acaba de nacer en el device. */
    public static void vramAlta(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        long ahora = VRAM.addAndGet(bytes);
        VRAM_PICO.accumulateAndGet(ahora, Math::max);
    }

    /** Un buffer se libero. */
    public static void vramBaja(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        VRAM.addAndGet(-bytes);
    }

    /** host -> device. */
    public static void subida(long bytes) {
        if (bytes > 0L) {
            SUBIDO.addAndGet(bytes);
        }
    }

    /** device -> host (un readback). */
    public static void bajada(long bytes) {
        if (bytes > 0L) {
            BAJADO.addAndGet(bytes);
            ESCRITURAS.incrementAndGet();
        }
    }

    /** Cierra una lectura: bytes y nanosegundos que tardo (incluida la espera). */
    public static void lectura(long bytes, long nanos) {
        if (bytes > 0L) {
            BAJADO.addAndGet(bytes);
        }
        LECTURAS.incrementAndGet();
        if (nanos > 0L) {
            LECTURAS_NS.addAndGet(nanos);
        }
    }

    public static long vramViva() {
        return VRAM.get();
    }

    public static long vramPico() {
        return VRAM_PICO.get();
    }

    public static long subido() {
        return SUBIDO.get();
    }

    public static long bajado() {
        return BAJADO.get();
    }

    public static long lecturas() {
        return LECTURAS.get();
    }

    public static long lecturaMediaNs() {
        long n = LECTURAS.get();
        return n == 0 ? 0L : LECTURAS_NS.get() / n;
    }

    public static void reiniciar() {
        VRAM.set(0L);
        VRAM_PICO.set(0L);
        SUBIDO.set(0L);
        BAJADO.set(0L);
        LECTURAS.set(0L);
        LECTURAS_NS.set(0L);
        ESCRITURAS.set(0L);
    }

    /**
     * Una linea compacta para el resumen del harness. **Es la que hay que leer en cada A/B**:
     * si `bajado` crece mucho mas rapido que `subido`, estamos leyendo de mas; si `vramPico` se
     * acerca a la VRAM de la tarjeta, el pool de staging y las celdas en vuelo hay que bajarlos.
     */
    public static String resumen() {
        return String.format(java.util.Locale.ROOT,
                "vram=%dMB pico=%dMB | subido=%dMB bajado=%dMB (ratio %.2f) | lecturas=%d"
                        + " media=%.2fms",
                vramViva() >> 20, vramPico() >> 20, subido() >> 20, bajado() >> 20,
                subido() == 0L ? 0.0 : bajado() / (double) subido(),
                lecturas(), lecturaMediaNs() / 1_000_000.0);
    }
}
