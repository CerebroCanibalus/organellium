// [DELTA] Organellium (2026-10-20) - Module: neoforge - SONDA SERVER-SIDE del pipeline.
//
// QUE MIDE (y por que hace falta):
//   El numero que todos citan como "la espera del worldgen" (`received->ready` p50 242ms /
//   p95 3,6s) es de CAUCE, el pipeline de MALLADO del CLIENTE:
//     render/bridge/cauce/metrics/ChunkLifecycleMetrics.java:53
//       public synchronized void recordChunkReceived(ClientLevel world, ...)
//   O sea: mide cuando el cliente puede mallar, NO cuando el servidor entrego el chunk.
//   Con esa metrica se atribuyo al servidor un problema que puede ser del cliente
//   (docs/architecture/worldgen-cuello-2026-10-17.md s9).
//
//   Esta sonda mide la latencia REAL DEL SERVIDOR:
//     request = el servidor se compromete a generar el chunk
//               (`ChunkMap.scheduleGenerationTask`).
//     ready   = el chunk esta FULL, post-procesado y listo para enviarse
//               (`ChunkMap.prepareTickingChunk` completo).
//   Y la reporta con la LEY DE LITTLE (L = X * W): tasa, residencia media y vuelo observado.
//   Si X*W != vuelo observado, el instrumento o la poblacion estan mal (regla del proyecto).
//
// QUE NO ES (limites declarados):
//   1. Solo cuenta chunks que llegan a TICKING (los que no tickean no generan request/ready).
//   2. El request es "el servidor se comprometio", no "el jugador pidio": hay 1-2 saltos de
//      ticket entre la intencion del jugador y esta marca. Para la latencia QUE SIENTE el
//      jugador falta el tramo ticket->request (TODO declarado, no medido).
//   3. El histogramo tiene 1 ms de granularidad hasta 2047 ms; por encima va a un bucket
//      deoverflow (el maximo y la media exactos si se siguen Midiendo aparte).
//
// Default ON (kill-switch: -Dorganellium.probe.pipeline=false). Kill-switch de MIXIN con
// prefijo `?` (default TRUE) => ver mixin/MixinPlugin.java (FLAG_GATED_MIXINS).
package team.visceral.organellium.worldgen;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.status.ChunkStatus;

import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.concurrent.atomic.LongAdder;

/**
 * Sonda server-side: request -> ready por chunk, con histogramas y Ley de Little.
 *
 * <p>Costo: dos escrituras por chunk (un `put` y un `remove` en un mapa concurrente) y un
 * `incrementAndGet` en un `AtomicLongArray`. Sin asignaciones por chunk (el mapa guarda un
 * `Long` boxed... eso SI aloca; ver nota de memoria).</p>
 *
 * <p><b>Memoria</b>: el mapa de vuelo guarda un `Long` por chunk en vuelo. Con vista 32 eso
 * son ~4.000 entradas = ~64 KB ( boxing de Long = 24 B + tabla ). El tope duro esta en
 * {@link #MAX_INFLIGHT}: al superarlo se purgan las entradas viejas (y se avisa), para que
 * una fuga no se coma la heap.</p>
 */
public final class ServerChunkPipeline {

    /** Kill-switch. Prefijo `?` = default TRUE (ver MixinPlugin). */
    private static final boolean ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.probe.pipeline", "true"));

    /**
     * Buckets LOG-ESPACIADOS (2 por octava): la resolucion de 1 ms solo servia hasta 2 s y
     * el caso interesante (la latencia server-side medida) cae en 2-30 s, o sea en overflow.
     * Con 2 buckets por octava, el bucket i cubre [2^(i/2), 2^((i+1)/2)) ms => ~40% de error
     * relativo, que es suficiente para un percentil y MUCHO mas util que ">2047".
     */
    private static final int BUCKETS = 48;
    private static final int OVERFLOW = BUCKETS;

    /** Tope de chunks en vuelo observados (vista 32 => ~4.000; 8x de margen). */
    private static final int MAX_INFLIGHT = 40_000;

    private static final ServerChunkPipeline INSTANCE = new ServerChunkPipeline();

    /** chunkKey -> nanos del request (solo el PRIMERO cuenta: los reschedule no reinician). */
    private final ConcurrentHashMap<Long, Long> inflight = new ConcurrentHashMap<>();
    /** Conteo por bucket de latencia (ms). */
    private final AtomicLongArray histCount = new AtomicLongArray(BUCKETS + 1);
    /** Suma de ns por bucket (para la media dentro del bucket). */
    private final AtomicLongArray histSumNs = new AtomicLongArray(BUCKETS + 1);

    private final LongAdder totalCount = new LongAdder();
    private final LongAdder totalSumNs = new LongAdder();
    private final LongAdder failedCount = new LongAdder();
    /** Maximo de latencia (LongAdder no tiene accumulateAndGet: es un AtomicLong). */
    private final java.util.concurrent.atomic.AtomicLong maxNs = new java.util.concurrent.atomic.AtomicLong();
    private final LongAdder purgedCount = new LongAdder();

    /** Ventana para la tasa (Little). */
    private final LongAdder windowCount = new LongAdder();
    private final LongAdder windowSumNs = new LongAdder();
    private volatile long windowStartNanos = System.nanoTime();

    private ServerChunkPipeline() {
    }

    public static ServerChunkPipeline getInstance() {
        return INSTANCE;
    }

    public static boolean enabled() {
        return ENABLED;
    }

    /**
     * El servidor se compromete a dejar este chunk en el status pedido.
     *
     * <p>Solo se cuenta el status FULL: es el que el jugador espera (el chunk que le mandan).
     * Los status menores son trabajo INTERMEDIO (la capa SS de un vecino) y contarlos mezclaba
     * poblaciones (=> la Ley de Little no cerraba).</p>
     */
    public void request(ChunkPos pos, ChunkStatus status) {
        if (!ENABLED || status != ChunkStatus.FULL) {
            return;
        }
        long key = pos.toLong();
        if (inflight.size() > MAX_INFLIGHT) {
            purgeOld(System.nanoTime());
        }
        // putIfAbsent: el primer request manda (los reschedule suben el status, no reinician).
        inflight.putIfAbsent(key, System.nanoTime());
    }

    /** El chunk esta FULL y listo para enviarse. */
    public void ready(ChunkPos pos, boolean success) {
        if (!ENABLED) {
            return;
        }
        Long start = inflight.remove(pos.toLong());
        if (start == null) {
            return;
        }
        long ns = System.nanoTime() - start;
        record(ns, success);
    }

    private void record(long ns, boolean success) {
        int bucket = bucketOf(ns / 1_000_000L);
        histCount.incrementAndGet(bucket);
        histSumNs.addAndGet(bucket, ns);
        totalCount.increment();
        totalSumNs.add(ns);
        windowCount.increment();
        windowSumNs.add(ns);
        if (!success) {
            failedCount.increment();
        }
        maxNs.accumulateAndGet(ns, Math::max);
    }

    /** Indice del bucket log-espaciado (2 por octava) para una latencia en ms. */
    private static int bucketOf(long ms) {
        if (ms <= 0) {
            return 0;
        }
        // floor(2 * log2(ms+1)) sin math: el bit mas alto da la octava y el bit siguiente
        // decide el sub-bucket (2 buckets por octava).
        long v = ms + 1;
        int oct = 63 - Long.numberOfLeadingZeros(v);
        int idx = oct * 2;
        if (oct > 0 && ((v >>> (oct - 1)) & 1L) != 0L) {
            idx += 1;
        }
        return idx >= BUCKETS ? OVERFLOW : idx;
    }

    /** Limite inferior del bucket en ms (para el reporte). */
    private static double bucketLowerMs(int idx) {
        if (idx <= 0) {
            return 0.0;
        }
        return Math.pow(2.0, idx / 2.0) - 1.0;
    }

    /** Purga las entradas en vuelo mas viejas que `maxAgeNs` (fuga, no caso normal). */
    private void purgeOld(long now) {
        long maxAgeNs = 120_000_000_000L;
        int before = inflight.size();
        for (Map.Entry<Long, Long> e : inflight.entrySet()) {
            if (now - e.getValue() > maxAgeNs) {
                inflight.remove(e.getKey(), e.getValue());
            }
        }
        int removed = before - inflight.size();
        if (removed > 0) {
            purgedCount.add(removed);
        }
    }

    /**
     * Percentil (ms). Devuelve el LIMITE INFERIOR del bucket (log-espaciado) => es una
     * underestimate con error de ~40% (declarado). -1 = overflow.
     */
    public long percentileMs(double p) {
        long total = totalCount.sum();
        if (total <= 0) {
            return 0L;
        }
        long target = (long) Math.ceil(total * p);
        long acc = 0;
        for (int i = 0; i < histCount.length(); i++) {
            acc += histCount.get(i);
            if (acc >= target) {
                if (i >= BUCKETS) {
                    return -1L;
                }
                return (long) bucketLowerMs(i);
            }
        }
        return -1L;
    }

    /**
     * [DELTA] I5 (2026-10-21): los numeros del gate, sin parsear el reporte.
     *
     * @return los fallos (peticiones que no llegaron a ready)
     */
    public long fallidas() {
        return failedCount.sum();
    }

    /** [DELTA] I5: las peticiones medidas (n de la ventana total). */
    public long medidas() {
        return totalCount.sum();
    }

    /** [DELTA] I5: la tasa de la VENTANA en chunks/s (la X de la Ley de Little). */
    public double tasa() {
        long now = System.nanoTime();
        double ventanaSec = (now - windowStartNanos) / 1e9;
        long w = windowCount.sum();
        return ventanaSec > 0.05 ? w / ventanaSec : 0.0;
    }

    /** Reporte de una linea. Sin logs: la decide el que llama (harness / comando). */
    public String report() {        long n = totalCount.sum();
        long sumNs = totalSumNs.sum();
        long max = maxNs.get();
        long inflightNow = inflight.size();
        // Ventana de Little.
        long now = System.nanoTime();
        long windowNs = now - windowStartNanos;
        double windowSec = windowNs / 1e9;
        long wCount = windowCount.sum();
        long wSumNs = windowSumNs.sum();
        double x = windowSec > 0.05 ? wCount / windowSec : 0.0;      // chunks/s
        double w = wCount > 0 ? (wSumNs / (double) wCount) / 1e6 : 0.0; // ms
        double lPred = x * w / 1000.0;                                     // en chunks
        double lObs = inflightNow;
        return String.format(Locale.ROOT,
                "[Pipeline] server request->ready n=%d p50=%s p95=%s p99=%s max=%.0fms "
                        + "fail=%d | vuelo=%d (Little: X=%.2f ch/s W=%.0fms => L=%.0f%s; "
                        + "Little SOLO vale en regimen permanente, el pregen es una rafaga) purgados=%d",
                n, fmtPct(percentileMs(0.50)), fmtPct(percentileMs(0.95)),
                fmtPct(percentileMs(0.99)), max / 1e6, failedCount.sum(),
                inflightNow, x, w, lPred, (lObs > 0 && lPred > 0 && Math.abs(lPred - lObs) / lObs > 0.5)
                        ? " DESCUADRE" : "", purgedCount.sum());
    }

    private static String fmtPct(long ms) {
        if (ms < 0) {
            return ">4.6e6ms";
        }
        return ms + "ms";
    }

    /** Resetea la ventana de Little (para medir por tramos). */
    public void resetWindow() {
        windowStartNanos = System.nanoTime();
        windowCount.reset();
        windowSumNs.reset();
    }
}
