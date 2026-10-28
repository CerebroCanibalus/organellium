// [DELTA] Organellium (2026-10-28) - Module: neoforge - G3.1: primeHeightmaps data-parallel.
//
// LA CUENTA (vanilla `Heightmap.primeHeightmaps`): por cada columna (x,z) de la rejilla 16x16 y
// por cada Heightmap.Types, el resultado es INDEPENDIENTE. Para cada tipo es "la Y mas alta
// (recorriendo de arriba abajo desde `getHighestSectionPosition()+16-1`) que tenga un bloque NO
// aire y que pase el predicado del tipo"; si no hay ninguna, el mapa queda en su default
// (offset 0 => minBuildHeight). Los dos detalles del cuerpo de vanilla que PARECEN estado
// compartido NO lo son:
//   - `objectlist` se vuelve a LLENAR al principio de cada columna y el iterator se rebobina con
//     `back(i)` => las ocurrencias repetidas del MISMO Heightmap escriben el MISMO valor en la
//     misma Y (`remove()` quita una a una) y nunca bajan de esa Y porque el tipo ya no esta.
//   - el `break` solo ocurre cuando TODOS los tipos encontraron su bloque.
// => paralelizar por (columna, tipo) es SEMANTICA IDENTICA, no una aproximacion. La puerta esta
// en `PolisomaHeightmapTest`, que transcribe el cuerpo de vanilla VERBATIM (con la lista que
// crece) y compara columna a columna contra este camino. (o_o)
//
// POR QUE CPU PARALELA Y NO GPU (ley L14): el prime cuesta ~0.45 ms/chunk y vanilla lo llama
// ~3.3 veces por chunk. Un despacho de la casa cuesta ~3.2 ms (medido en CARVERS) cuando el lote
// es 1: la GPU seria IMPUESTO sobre un trabajo que ya es tiny. La concurrencia util aqui no
// necesita a nadie mas que al hilo que la pide. (mu_mu)
//
// EL UNICO RIESGO REAL ES LA ESCRITURA: `SimpleBitStorage.set` hace read-modify-write sobre un
// `long` (9 bits por entrada en un mundo de 384 => ~7 columnas por palabra) => escribir en
// paralelo PIERDE actualizaciones de forma silenciosa. Por eso hay DOS FASES: calcular (paralelo,
// solo lee) y aplicar (secuencial, escribe). Es el mismo patron de `CarveGraph`/`CarveApply`. (x_x)
//
// Lectura concurrente: `ProtoChunk.getBlockState` es lectura PURA (`getSection(idx)` es un
// `sections[i]` y `PalettedContainer.get` no toca el ThreadingDetector, que solo guarda las
// ESCRITURAS). Nadie mas muta este chunk mientras su paso de worldgen corre en este hilo. (o_-)
package team.visceral.organellium.polisoma;

import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;
import team.visceral.organellium.polisoma.mixin.IHeightmapWriter;

public final class PolisomaHeightmap {

    /** Alias de la bandera de Polisoma (una sola fuente: {@link PolisomaFlags}). (o_o) */
    public static final String FLAG = PolisomaFlags.HEIGHTMAP_PAR;

    /** Alias de la bandera de hilos. (mu_mu) */
    public static final String FLAG_HILOS = PolisomaFlags.HEIGHTMAP_HILOS;

    /** Columnas por bloque de la rejilla (vanilla: 16x16). (o_-) */
    public static final int COLUMNAS = 256;

    private PolisomaHeightmap() {
    }

    /** Lectura de bloque abstracta: en produccion es `chunk.getBlockState`, en el test un mundo. (o_-) */
    @FunctionalInterface
    public interface Bloque {
        BlockState en(int x, int y, int z);
    }

    /**
     * Se LEE VIGENTE en cada llamada (landmine 18: un `static final` horneado en el init de clase
     * se queda con el valor de antes de que otro codigo lo cambie). (o_-)
     */
    public static boolean enabled() {
        return PolisomaFlags.heightmapPar();
    }

    /** Hilos del reparto, leidos VIGENTES y acotados al tamano del pool. (x_x) */
    public static int hilos() {
        return PolisomaFlags.heightmapHilos();
    }

    private static volatile ExecutorService pool;

    private static ExecutorService pool() {
        ExecutorService p = pool;
        if (p != null) {
            return p;
        }
        synchronized (PolisomaHeightmap.class) {
            if (pool == null) {
                int n = Math.min(PolisomaFlags.heightmapHilos(), Math.max(1, Runtime.getRuntime().availableProcessors()));
                pool = Executors.newFixedThreadPool(n, r -> {
                    Thread t = new Thread(r, "organellium-polisoma-heightmap");
                    t.setDaemon(true);
                    return t;
                });
            }
            return pool;
        }
    }

    /** Un `Bloque` sobre el chunk con su PROPIO MutableBlockPos (uno por hilo: cero carreras). (o_-) */
    private static Bloque sobre(ChunkAccess chunk) {
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        return (x, y, z) -> {
            pos.set(x, y, z);
            return chunk.getBlockState(pos);
        };
    }

    /**
     * Sustituye a `Heightmap.primeHeightmaps` cuando la bandera esta ON.
     *
     * @return nanos del camino paralelo, o {@code -1} si DECLINA (no hay tipos, el accessor no
     *         aplico, o el reparto fallo) y el llamador debe dejar correr vanilla. (o_O)
     */
    public static long prime(ChunkAccess chunk, Set<Heightmap.Types> types) {
        long t0 = System.nanoTime();
        if (types.isEmpty()) {
            return -1L;
        }
        Heightmap.Types[] tipos = types.toArray(new Heightmap.Types[0]);
        int n = tipos.length;
        if (n > 8) {
            // Nadie tiene mas de 6 tipos; un numero raro = alguien metio un enum con otro tamano
            // y no queremos que el reparto cambie de forma sin que alguien lo mire. (o_O)
            return -1L;
        }

        // (1) Resolver los mapas y los writers EN EL HILO QUE LLAMA. `getOrCreateHeightmapUnprimed`
        // MUTA el mapa del chunk: hacerlo dentro del reparto seria una carrera de manual. (x_x)
        Heightmap[] mapas = new Heightmap[n];
        IHeightmapWriter[] writers = new IHeightmapWriter[n];
        for (int t = 0; t < n; t++) {
            mapas[t] = chunk.getOrCreateHeightmapUnprimed(tipos[t]);
            if (!(mapas[t] instanceof IHeightmapWriter)) {
                // El mixin accessor no aplico => declinar. NADA se ha escrito todavia. (mu_mu)
                return -1L;
            }
            writers[t] = (IHeightmapWriter) mapas[t];
        }

        @SuppressWarnings("unchecked")
        Predicate<BlockState>[] predicados = new Predicate[n];
        for (int t = 0; t < n; t++) {
            predicados[t] = tipos[t].isOpaque();
        }

        int minY = chunk.getMinBuildHeight();
        int arriba = chunk.getHighestSectionPosition() + 16;

        // off[t*256 + col] = altura - minY. 0 = sin match (= default de vanilla). El centinela es
        // EXACTO: un match siempre es >= 1 porque y >= minY. (^o^)
        int[] off = new int[n * COLUMNAS];

        int hilos = hilos();
        if (hilos <= 1) {
            calcular(sobre(chunk), predicados, 0, COLUMNAS, minY, arriba, off, n);
        } else if (!repartir(chunk, predicados, minY, arriba, off, n, hilos)) {
            return -1L;
        }

        // (2) Fase secuencial: escribir. `setHeight` toca un `long` compartido por varias
        // columnas => aqui NO se puede repartir. (mu_mu)
        aplicar(writers, minY, off, n);
        return System.nanoTime() - t0;
    }

    /** Vuelca los offsets a los heightmaps, en secuencia. (o_-) */
    static void aplicar(IHeightmapWriter[] writers, int minY, int[] off, int n) {
        for (int t = 0; t < n; t++) {
            IHeightmapWriter w = writers[t];
            int base = t << 8;
            for (int col = 0; col < COLUMNAS; col++) {
                w.organellium$setHeight(col & 15, col >> 4, minY + off[base + col]);
            }
        }
    }

    /** Reparte las 256 columnas en `hilos` tramos contiguos y espera a todos. (o_-) */
    private static boolean repartir(ChunkAccess chunk, Predicate<BlockState>[] predicados, int minY,
                                    int arriba, int[] off, int n, int hilos) {
        ExecutorService p = pool();
        Future<?>[] futuros = new Future<?>[hilos];
        int resto = COLUMNAS % hilos;
        int tam = COLUMNAS / hilos;
        int desde = 0;
        try {
            for (int i = 0; i < hilos; i++) {
                int hasta = desde + tam + (i < resto ? 1 : 0);
                final int d = desde;
                final int h = hasta;
                final Bloque bloque = sobre(chunk);
                Callable<Void> tarea = () -> {
                    calcular(bloque, predicados, d, h, minY, arriba, off, n);
                    return null;
                };
                futuros[i] = p.submit(tarea);
                desde = hasta;
            }
            for (Future<?> f : futuros) {
                f.get();
            }
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return false;
        } catch (java.util.concurrent.ExecutionException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Calcula los offsets de las columnas [desde, hasta). SOLO LEE el mundo y escribe en `off`
     * (indices disjuntos por tramo) => seguro en paralelo. (o_O)
     */
    public static void calcular(Bloque bloque, Predicate<BlockState>[] predicados, int desde,
                                int hasta, int minY, int arriba, int[] off, int n) {
        for (int col = desde; col < hasta; col++) {
            int x = col & 15;
            int z = col >> 4;
            int pendientes = n;
            for (int y = arriba - 1; y >= minY; y--) {
                BlockState estado = bloque.en(x, y, z);
                // Vanilla salta el aire ANTES de los predicados: mismo orden, mismo resultado. (o_-)
                if (estado.is(Blocks.AIR)) {
                    continue;
                }
                for (int t = 0; t < n; t++) {
                    int idx = (t << 8) | col;
                    if (off[idx] != 0) {
                        continue;
                    }
                    if (predicados[t].test(estado)) {
                        off[idx] = y + 1 - minY;
                        pendientes--;
                    }
                }
                if (pendientes == 0) {
                    break;
                }
            }
        }
    }

    /** Forma del transporte del paralelo (para el informe del orquestador). (mu_mu) */
    public static String describe() {
        return "heightmapPar(hilos=" + hilos() + ")";
    }
}
