// [DELTA] Organellium (2026-10-28) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-10-28) EL CONTADOR DE PEAJES: lo que un trabajo cuesta SOLO por ir al device.
 *
 * <p>POR QUE EXISTE: `GpuTelemetria` cuenta bytes y latencia de lectura, y su propio README dice
 * que "lo que dolia era quien espera, no cuanto tarda". Pero no habia NADA que contara lo que se
 * paga por llamada: `clCreateBuffer`, `clFinish`, `clWaitForEvents`, encolados y esperas. Sin ese
 * numero, "el peaje de la CPU" es opinion. Medido el 2026-10-28 en una celda del coral: 50-65 ms
 * de host contra ~5-8 ms de device, con ~30 buffers creados y ~7 sincronizaciones por celda.
 *
 * <p>QUE CUENTA (por celda, y acumulado):
 * <ul>
 *   <li><b>buffers</b> creados / liberados: cada `clCreateBuffer` es una llamada al driver, y con
 *       {@code CL_MEM_COPY_HOST_PTR} ademas es una transferencia sincrona implicita.</li>
 *   <li><b>finish</b> y <b>esperas</b>: cada uno es una barrera; en cola in-order espera TODO lo
 *       anterior.</li>
 *   <li><b>lecturas/escrituras</b> y sus bytes: el numero que hay que bajar (VRAM, no PCIe).</li>
 *   <li><b>nsEncolar</b> contra <b>nsEsperar</b>: separa "el driver no me deja encolar" de "el
 *       device no ha terminado". Son dos problemas distintos con dos curas distintas.</li>
 *   <li><b>hitos</b> por etapa (hojas / rango / ensamblar / niveles / tabla / superficies...):
 *       el reparto fino, para no volver a atribuir a la GPU lo que hace la CPU.</li>
 * </ul>
 *
 * <p>REGLA (L5): el instrumento nace con flag propio, {@code -Dorganellium.gpu.peajes=true}, y
 * apagado no toca nada (todos los puntos son un `if (!ON) return`). No se enciende en un A/B de
 * tasa: es diagnostico.
 *
 * <p>REGLA (L7): el reparto se publica POR CELDA y con los contadores de la ventana, no sumando
 * medianas de etapas distintas.
 */
public final class GpuPeajes {

    /** [DELTA] El interruptor. Default OFF: el diagnostico no vive dentro de la medicion. (x_x) */
    public static final boolean ON =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.peajes", "false"));

    // ---- contadores de cruce ----
    public static final AtomicLong CELDAS = new AtomicLong();
    public static final AtomicLong BUFFERS = new AtomicLong();
    public static final AtomicLong LIBERADOS = new AtomicLong();
    public static final AtomicLong FINISH = new AtomicLong();
    public static final AtomicLong ESPERAS = new AtomicLong();
    public static final AtomicLong LECTURAS = new AtomicLong();
    public static final AtomicLong ESCRITURAS = new AtomicLong();
    /** [DELTA] (2026-11-03) De las escrituras, cuantas fueron bloqueantes (barreras). (x_x) */
    public static final AtomicLong BARRERAS = new AtomicLong();
    public static final AtomicLong BYTES_BAJADA = new AtomicLong();
    public static final AtomicLong BYTES_SUBIDA = new AtomicLong();
    /** Nanos que el HOST se queda dentro de la llamada de encolado (driver lleno o serializando). */
    public static final AtomicLong NS_ENCOLAR = new AtomicLong();
    /** Nanos que el HOST se queda esperando al device (finish / wait / readback bloqueante). */
    public static final AtomicLong NS_ESPERAR = new AtomicLong();

    // ---- hitos por etapa (mismo criterio: nanos de MURO del host, que es lo que cuesta) ----
    public static final int SUPERFICIES = 0;
    public static final int RINON = 1;
    public static final int REGLAS = 2;
    public static final int EMPAQUETAR = 3;
    public static final int HOJAS = 4;
    public static final int RANGO = 5;
    public static final int ENSAMBLAR = 6;
    public static final int TABLA_RUIDOS = 7;
    public static final int TABLA_HOST = 8;
    public static final int TABLA_KERNEL = 9;
    public static final int MEDULA = 10;
    public static final int OTROS = 11;
    /** [DELTA] 28/10 lo que cuesta CREAR los temporales de una celda (churn de buffers). (x_x) */
    public static final int BUFFERS_RINON = 12;
    public static final int BUFFERS_REGLAS = 13;
    /** [DELTA] 28/10 el lote de ruidos: espera del despachador vs cuerpo del encolado. (x_x) */
    public static final int LOTE_COLA = 14;
    public static final int LOTE_CUERPO = 15;
    /** [DELTA] 28/10 del cuerpo: subidas / kernels / copias (cada `clEnqueue*` se paga). (x_x) */
    public static final int LOTE_UP = 16;
    public static final int LOTE_KER = 17;
    public static final int LOTE_COP = 18;
    /** [DELTA] 28/10 prologo CPU de las reglas (nodos, biomas, esquinas). (x_x) */
    public static final int TABLA_CPU = 19;

    private static final int N_HITOS = 20;

    public static final String[] NOMBRES = {
            "superficies", "rinon", "reglas", "empaquetar", "hojas", "rango",
            "ensamblar", "tablaRuidos", "tablaHost", "tablaKernel", "medula", "otros",
            "buffersRinon", "buffersReglas", "loteCola", "loteCuerpo", "loteUp", "loteKer", "loteCop", "tablaCpu"};

    private static final AtomicLong[] NS = new AtomicLong[N_HITOS];

    static {
        for (int i = 0; i < N_HITOS; i++) {
            NS[i] = new AtomicLong();
        }
    }

    private GpuPeajes() {
    }

    /** Marca el arranque de una celda (denominador de todos los ratios). (o_-) */
    public static void celda() {
        if (ON) {
            CELDAS.incrementAndGet();
        }
    }

    /** t0 de un tramo; 0 si el instrumento esta apagado (y entonces `hito` no hace nada). (o_-) */
    public static long t0() {
        return ON ? System.nanoTime() : 0L;
    }

    /** Cierra un tramo con nombre. `desde == 0` (instrumento apagado) es no-op. (o_-) */
    public static void hito(int cual, long desde) {
        if (ON && desde != 0L) {
            NS[cual].addAndGet(System.nanoTime() - desde);
        }
    }

    public static void buffers(int n) {
        if (ON) {
            BUFFERS.addAndGet(n);
        }
    }

    public static void liberados(int n) {
        if (ON) {
            LIBERADOS.addAndGet(n);
        }
    }

    public static void finish(long desde) {
        if (!ON) {
            return;
        }
        FINISH.incrementAndGet();
        if (desde != 0L) {
            NS_ESPERAR.addAndGet(System.nanoTime() - desde);
        }
    }

    public static void espera(long desde) {
        if (!ON) {
            return;
        }
        ESPERAS.incrementAndGet();
        if (desde != 0L) {
            NS_ESPERAR.addAndGet(System.nanoTime() - desde);
        }
    }

    public static void lectura(long bytes, long desde) {
        if (!ON) {
            return;
        }
        LECTURAS.incrementAndGet();
        BYTES_BAJADA.addAndGet(bytes);
        if (desde != 0L) {
            NS_ESPERAR.addAndGet(System.nanoTime() - desde);
        }
    }

    public static void escritura(long bytes) {
        if (!ON) {
            return;
        }
        ESCRITURAS.incrementAndGet();
        BYTES_SUBIDA.addAndGet(bytes);
    }

    /**
     * [DELTA] (2026-11-03) ESCRITURA BLOQUEANTE: en una cola in-order la llamada no vuelve
     * hasta que termina TODO lo encolado antes, asi que cada una es una barrera de verdad. Se
     * cuenta aparte porque el numero que hay que bajar es este, no `escrituras` (una escritura
     * asincrona se encola y sigue). (x_x)
     */
    public static void escrituraBloqueante(long bytes, long desde) {
        if (!ON) {
            return;
        }
        ESCRITURAS.incrementAndGet();
        BYTES_SUBIDA.addAndGet(bytes);
        BARRERAS.incrementAndGet();
        if (desde != 0L) {
            NS_ESPERAR.addAndGet(System.nanoTime() - desde);
        }
    }

    /** Cierra un encolado: lo que tardo la LLAMADA (no el kernel). (o_-) */
    public static void encolar(long desde) {
        if (ON && desde != 0L) {
            NS_ENCOLAR.addAndGet(System.nanoTime() - desde);
        }
    }

    /** Una linea con el reparto POR CELDA. Vacia si el instrumento esta apagado. */
    public static String resumen() {
        if (!ON) {
            return "";
        }
        long n = Math.max(1L, CELDAS.get());
        StringBuilder sb = new StringBuilder(320);
        sb.append("[peajes] celdas=").append(CELDAS.get())
                .append(" buffers/celda=").append(BUFFERS.get() / n)
                .append(" liberados/celda=").append(LIBERADOS.get() / n)
                .append(" finish/celda=").append(FINISH.get() / n)
                .append(" esperas/celda=").append(ESPERAS.get() / n)
                .append(" lecturas/celda=").append(LECTURAS.get() / n)
                .append(" escrituras/celda=").append(ESCRITURAS.get() / n)
                .append(" bloqueantes/celda=").append(BARRERAS.get() / n)
                .append(" MBbajada/celda=").append(BYTES_BAJADA.get() / n / 1_048_576L)
                .append(" MBsubida/celda=").append(BYTES_SUBIDA.get() / n / 1_048_576L)
                .append(" msEncolar/celda=").append(NS_ENCOLAR.get() / n / 1_000_000L)
                .append(" msEsperar/celda=").append(NS_ESPERAR.get() / n / 1_000_000L);
        sb.append(" | hitos/celda:");
        for (int i = 0; i < N_HITOS; i++) {
            long ms = NS[i].get() / n / 1_000_000L;
            if (ms > 0L) {
                sb.append(' ').append(NOMBRES[i]).append('=').append(ms).append("ms");
            }
        }
        return sb.toString();
    }
}