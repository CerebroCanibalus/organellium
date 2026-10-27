// [DELTA] Organellium (2026-10-18) - F0.1 del plan post-noche: MICROBENCH DEL PRIMITIVO.
//
// POR QUE EXISTE
// ==============
// Medido en el juego: llevar el paralelismo de 0,81 a 2,57 (x3,17) encarece el trabajo por chunk
// x1,72 => la tasa solo sube x1,83. La contencion esta CUANTIFICADA, pero hay 4 sospechosos y solo
// uno es memoria:
//   (a) jerarquia de memoria (cache/bandwidth/footprint)  <- lo unico que este test puede decidir
//   (b) sobresuscripcion (el pregen corre cliente + server + motor de luz en el MISMO proceso)
//   (c) frecuencia/thermal (6 nucleos activos bajan de MHz)
//   (d) la propia telemetria del juego (PregenPhaseStats escribe en CHMs por fase y por hilo)
//
// EL DISCRIMINADOR: MISMO TRABAJO, DOS FOOTPRINTS.
//   - `dense` : cada hilo escribe DENS0 en su buffer (~0,38 MB con iters=6)
//   - `spread`: el MISMO numero de operaciones sobre un buffer 64x mas grande (~24 MB)
//   Lectura:
//     * dense escala ~lineal (>=4x a 6 hilos) y spread satura => el juego (denso y chico) NO esta
//       limitado por memoria en el primitivo => la culpa es (b)/(c)/(d) => FASE 1b.
//     * dense TAMBIEN satura (~2-3x)                          => es (a) memoria => FASE 1 (bytes).
//
// QUE REPLICA (fiel a vanilla, sin Minecraft)
// ==========================================
// 1) Geometria REAL de 1 chunk: 768 celdas (4 XZ x 48 Y) de 4x8x4 = 128 bloques => 98.304 bloques.
// 2) El hot loop de NoiseChunk.fillAllDirectly con el HOISTING que hace nuestro mixin: A y B
//    (lerp de fy/fx) se calculan UNA vez por (by,bx) y el loop interno (bz) es un solo lerp.
//    Mth.lerp3 = lerp(f, lerp(e, lerp(d,g,h), lerp(d,i,j)), lerp(e, lerp(d,k,l), lerp(d,m,n)))
//    con lerp(d,a,b) = a + d*(b-a).
// 3) La escritura bit-packed de PalettedContainer/BitStorage:
//    perLong = 64/bits; li = i/perLong; off = (i%perLong)*bits;
//    data[li] = (data[li] & ~(mask<<off)) | ((value&mask)<<off)
// 4) Lectura de las 8 "esquinas" del interpolador.
//
// ANTI-DCE: el workload DEVUELVE valores leidos del storage escrito (sink), asi que el JIT no puede
// eliminar las escrituras. Si el sink impreso es 0, la corrida NO vale (y el programa lo grita).
//
// Cada hilo tiene SU buffer y escribe offsets DISJUNTOS: lo que se mide es el AGREGADO
// (cache/bandwidth), no false sharing ni locks.
//
// COMO SE CORRE (sin Gradle, sin juego, sin red):
//   java scripts/perf/FillPrimitiveScaling.java             (6 chunks/hilo, 3 repes)
//   java scripts/perf/FillPrimitiveScaling.java 6 3 64      (iters, reps, dispersion)
import java.util.concurrent.atomic.AtomicLong;

public final class FillPrimitiveScaling {

    static final int CELL_W  = 4;      // bloques por celda en X y Z
    static final int CELL_H  = 8;      // bloques por celda en Y
    static final int CELLS_XZ = 4;     // 16/4
    static final int CELLS_Y  = 48;    // 384/8
    static final int BLOCKS_PER_CELL = CELL_W * CELL_W * CELL_H;                 // 128
    static final int BLOCKS = CELLS_XZ * CELLS_XZ * CELLS_Y * BLOCKS_PER_CELL;    // 98304

    static double lerp(double d, double a, double b) { return a + d * (b - a); }

    static void setBits(long[] data, int index, int bits, int value) {
        int perLong = 64 / bits;
        int li = index / perLong;
        int off = (index % perLong) * bits;
        long mask = (1L << bits) - 1;
        data[li] = (data[li] & ~(mask << off)) | (((long) value & mask) << off);
    }

    /**
     * UN chunk = 768 celdas x 128 bloques. Por bloque: 1 lerp (hoisted A/B) + 1 escritura.
     * Devuelve un valor LEIDO del storage (anti-DCE).
     */
    static long workChunk(long[] storage, double[] c, int bits, int stride) {
        int i = 0;
        for (int cy = 0; cy < CELLS_Y; cy++) {
            for (int cx = 0; cx < CELLS_XZ; cx++) {
                for (int cz = 0; cz < CELLS_XZ; cz++) {
                    for (int by = 0; by < CELL_H; by++) {
                        double fy = (double) by / (double) CELL_H;
                        for (int bx = 0; bx < CELL_W; bx++) {
                            double fx = (double) bx / (double) CELL_W;
                            // A y B NO dependen de fz => constantes en el loop interno (el hoisting
                            // que hace NoiseChunkVectorFillMixin en el juego real).
                            double a = lerp(fy, lerp(fx, c[0], c[1]), lerp(fx, c[2], c[3]));
                            double b = lerp(fy, lerp(fx, c[4], c[5]), lerp(fx, c[6], c[7]));
                            for (int bz = 0; bz < CELL_W; bz++) {
                                double v = lerp((double) bz / (double) CELL_W, a, b);
                                int state = (v > 0.0) ? ((int) (v * 8.0) & 15) : 0;
                                setBits(storage, i * stride, bits, state);
                                i++;
                            }
                        }
                    }
                }
            }
        }
        // anti-DCE: leer lo escrito (posiciones que cubren todo el rango usado)
        return storage[0] + storage[(i / 2) * stride / (64 / bits)] + storage[((i - 1) * stride) / (64 / bits)];
    }

    static long sinkObserved;
    static double lastSeconds;

    static double run(int threads, int iters, int bits, int stride) throws Exception {
        int perLong = 64 / bits;
        long longsPerChunk = ((long) BLOCKS + perLong - 1) / perLong;
        long cap = longsPerChunk * iters * stride + 64;
        AtomicLong sink = new AtomicLong();
        Thread[] th = new Thread[threads];
        final long t0 = System.nanoTime();
        for (int t = 0; t < threads; t++) {
            final int id = t;
            th[t] = new Thread(() -> {
                long[] st = new long[(int) cap];              // buffer PROPIO por hilo
                double[] c = new double[8];
                for (int k = 0; k < 8; k++) c[k] = 0.5 + 0.01 * (id + 1) + 0.001 * k;
                long s = 0;
                for (int it = 0; it < iters; it++) s += workChunk(st, c, bits, stride);
                sink.addAndGet(s);
            }, "fill-" + t);
            th[t].start();
        }
        for (Thread x : th) x.join();
        lastSeconds = (System.nanoTime() - t0) / 1e9;
        sinkObserved = sink.get();
        return (double) threads * iters * BLOCKS / lastSeconds;      // ops/s
    }

    public static void main(String[] args) throws Exception {
        int iters  = args.length > 0 ? Integer.parseInt(args[0]) : 6;
        int reps   = args.length > 1 ? Integer.parseInt(args[1]) : 3;
        int spread = args.length > 2 ? Integer.parseInt(args[2]) : 64;
        int bits = 5;
        int cores = Runtime.getRuntime().availableProcessors();
        int[] threads = { 1, 2, 3, 4, 6, 8 };

        int perLong = 64 / bits;
        long longsPerChunk = ((long) BLOCKS + perLong - 1) / perLong;
        System.out.printf("FillPrimitiveScaling | cores=%d bloques/chunk=%d celdas=%d bits=%d iters=%d reps=%d%n",
                cores, BLOCKS, CELLS_XZ * CELLS_XZ * CELLS_Y, bits, iters, reps);
        System.out.printf("memoria por hilo: dense=%.2f MB   spread(x%d)=%.2f MB%n%n",
                longsPerChunk * iters * 8 / 1048576.0, spread,
                longsPerChunk * iters * spread * 8 / 1048576.0);

        System.out.println("modo     T    ops/s          scal     ms/1M-ops   sink");
        for (int[] mc : new int[][] { { 1, 0 }, { spread, 1 } }) {
            int stride = mc[0];
            String mode = mc[1] == 0 ? "dense " : "spread";
            double base = 0;
            for (int t : threads) {
                if (t > cores) continue;
                double best = 0, secs = 0;
                for (int r = 0; r < reps; r++) {
                    double ops = run(t, iters, bits, stride);
                    if (ops > best) { best = ops; secs = lastSeconds; }
                }
                if (base == 0) base = best;
                System.out.printf("%-8s %2d  %12.0f   %6.2fx   %9.2f   %d%n",
                        mode, t, best, best / base,
                        secs * 1000.0 / (((double) t * iters * BLOCKS) / 1e6), sinkObserved);
            }
            System.out.println();
        }
        System.out.println("LEER ASI:");
        System.out.println("  Si algun `sink` sale 0, la corrida NO VALE (el JIT elimino el trabajo).");
        System.out.println("  scal(T=6) en `dense` (footprint real del juego, ~0,4 MB/hilo) es lo que decide:");
        System.out.println("    >=4x  => el primitivo NO es el limite => FASE 1b (entorno: cliente+server+luz,");
        System.out.println("             frecuencia, o la telemetria del juego).");
        System.out.println("    ~2-3x => es memoria => FASE 1 (bajar bytes por chunk).");
        System.out.println("    Si dense escala y spread NO, la cache importa pero NO en el footprint del");
        System.out.println("    juego: la contencion medida en el juego viene de otro lado.");
    }

    private FillPrimitiveScaling() { }
}
