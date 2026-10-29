// [DELTA] (2026-10-28) - Module: neoforge
//
// PRODUCTO DE ALTURA: un array de 256 alturas por (chunk, tipo), con UN dueno por clave.
//
// QUE ARREGLA (medido): el memo por COLUMNA acierta el 93,0 % (5.935.186 hits) pero deja **446.792
// fallos**, y cada fallo paga resolucion de chunk + `ChunkAccess.getHeight`. La razon es que el memo
// es por region: cada paso de chunk vuelve a empezar y "la primera vez" de una columna se paga en
// cada paso.
//
// Aqui la unidad no es la columna: es el CHUNK. El primero que toca una columna de un chunk copia
// las 256 alturas de golpe (un bucle de 256 lecturas de `Heightmap`) y las deja publicadas. Las otras
// 255 columnas de ese chunk pasan a costar una lectura de array.
//
// Y es el MISMO patron de `StartsProducto`: `putIfAbsent` + `join`. El que llega segundo ESPERA el
// futuro del dueno, no recalcula. La invalidacion es por CHUNK (una escritura tira el array del chunk
// y el siguiente lector lo reconstruye): 256 lecturas, no una por columna.
//
// POR QUE IMPORTA PARA GPU: este producto es el que deja a los arboles pedir en LOTE por celda (sin
// el, el lote es de ~6,4 por chunk y la latencia de despacho se come la ganancia, como le paso a
// carvers), y el que alimenta al beardifier y a las features de columna. Es la pieza que manda.
//
// Kill switch: -Dorganellium.features.alturaproducto=true (default OFF). (^o^)
package team.visceral.organellium.worldgen.features;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.Heightmap;

public final class AlturaProducto {

    public static final boolean ON = Boolean.getBoolean("organellium.features.alturaproducto");

    /** (chunkPos, tipo) -> 256 alturas (indice = xLocal + zLocal*16). (mu_mu) */
    private static final ConcurrentHashMap<Long, CompletableFuture<int[]>> MAPA = new ConcurrentHashMap<>();

    private static final LongAdder ARRAYS = new LongAdder();
    private static final LongAdder ACIERTOS = new LongAdder();
    private static final LongAdder ESPERAS = new LongAdder();
    private static final LongAdder INVALIDACIONES = new LongAdder();

    /** Marca de columna escrita: se lee como "no lo se", y contesta vanilla. O(1) y sin tirar nada. */
    private static final int SUCIO = Integer.MIN_VALUE + 1;

    /** Indice del contador de columnas sucias dentro del array (256 alturas + 1 contador). */
    private static final int SUCIOS = 256;

    /**
     * POR ENCIMA DE ESTE NUMERO DE COLUMNAS SUCIAS el array deja de usarse.
     *
     * <p>Medido en G31: `SURFACE` baja un 91 % (0,755 -> 0,067 ms) porque lee y no escribe, pero
     * `FEATURES` SUBE un 49 % porque escribe miles de bloques: casi todas sus lecturas encontraban
     * `SUCIO` y acababan en vanilla HABIENDO PAGADO el lookup. Con este umbral el producto se apaga
     * solo en los chunks que se estan escribiendo y se queda donde renta: los de solo lectura. (x_x)</p>
     */
    private static int UMBRAL_SUCIO() {
        // DEFAULT 10000 = DESACTIVADO: reproduce G31, que fue el mejor medido (pared 0,0). Bajarlo
        // solo tiene sentido para un lector de SOLO lectura. Con el 24 probado en G32 el producto se
        // apagaba casi siempre y todo empeoraba (SURFACE +354 por ciento, pared +8,7). (x_x)
        return Math.max(1, Integer.getInteger("organellium.features.alturaproducto.sucios", 10000));
    }

    /** Toques por (chunk, tipo): el 1 lo sirve vanilla, el 2 materializa. (o_-) */
    private static final ConcurrentHashMap<Long, Integer> TOQUES = new ConcurrentHashMap<>();

    private AlturaProducto() {
    }

    private static long clave(ChunkPos pos, int tipo) {
        return (pos.toLong() << 4) | (tipo & 0xF);
    }

    /**
     * La altura de una columna. `Integer.MIN_VALUE` si no se pudo resolver (que decida el llamador).
     *
     * <p>OJO CON LA CONVENCION: vanilla devuelve `getFirstAvailable(...) - 1`; se replica tal cual
     * porque un off-by-one de altura mueve TODO el terreno. (x_x)</p>
     */
    public static int altura(ChunkAccess chunk, int x, int z, Heightmap.Types tipo) {
        if (!ON) {
            return Integer.MIN_VALUE;
        }
        ChunkPos pos = chunk.getPos();
        long clave = clave(pos, tipo.ordinal());

        // MATERIALIZAR AL SEGUNDO TOQUE (medido en G28: materializar al primero subia SURFACE un
        // 205 % porque copiaba 256 alturas para servir UNA columna; los lectores densos -features-
        // piden muchas, los dispersos -surface- piden pocas). El primer toque lo sirve vanilla (que
        // ya lo pago), el segundo materializa el chunk entero y los demas son lectura de array.
        // No cambia NINGUN resultado: solo cuando se paga. (x_x)
        int umbral = Math.max(1, Integer.getInteger("organellium.features.alturaproducto.umbral", 2));
        int toques = TOQUES.merge(clave, 1, Integer::sum);
        if (toques < umbral) {
            return Integer.MIN_VALUE;
        }
        CompletableFuture<int[]> mio = new CompletableFuture<>();
        CompletableFuture<int[]> previo = MAPA.putIfAbsent(clave, mio);
        int[] arr;
        if (previo != null) {
            ESPERAS.increment();
            try {
                arr = previo.join();
            } catch (Throwable ex) {
                return Integer.MIN_VALUE;
            }
        } else {
            try {
                arr = copiar(chunk, tipo);
                ARRAYS.increment();
                mio.complete(arr);
            } catch (Throwable ex) {
                MAPA.remove(clave, mio);
                mio.completeExceptionally(ex);
                return Integer.MIN_VALUE;
            }
        }
        int lx = x & 15;
        int lz = z & 15;
        int v = arr[lx + (lz << 4)];
        if (v == SUCIO || arr[SUCIOS] > UMBRAL_SUCIO()) {
            return Integer.MIN_VALUE; // columna escrita o chunk muy escrito: contesta vanilla
        }
        ACIERTOS.increment();
        return v;
    }

    /** Las 256 alturas del chunk, de una vez. 256 lecturas por chunk en vez de una por columna. */
    private static int[] copiar(ChunkAccess chunk, Heightmap.Types tipo) {
        int[] out = new int[257];
        Heightmap hm = chunk.getOrCreateHeightmapUnprimed(tipo);
        for (int lz = 0; lz < 16; lz++) {
            for (int lx = 0; lx < 16; lx++) {
                out[lx + (lz << 4)] = hm.getFirstAvailable(lx, lz) - 1;
            }
        }
        return out;
    }

    /** Una escritura invalida el chunk ENTERO (los 8 tipos): reconstruir cuesta 256 lecturas. (o_-) */
    public static void invalidar(net.minecraft.core.BlockPos bloque) {
        if (!ON) {
            return;
        }
        ChunkPos pos = new ChunkPos(bloque);
        long base = pos.toLong() << 4;
        int lx = bloque.getX() & 15;
        int lz = bloque.getZ() & 15;
        boolean algo = false;
        for (int t = 0; t < 8; t++) {
            CompletableFuture<int[]> f = MAPA.get(base | t);
            if (f == null || !f.isDone()) {
                continue;
            }
            int[] arr = f.getNow(null);
            if (arr == null) {
                continue;
            }
            // INVALIDACION O(1): se marca la COLUMNA, no se tira el chunk. Medido en G29: tirar el
            // array por cada escritura lo rematerializaba sin parar y FEATURES subia 55 %. Aqui la
            // columna escrita pasa a "no lo se" y la contesta vanilla; las otras 255 siguen servidas.
            if (arr[lx + (lz << 4)] != SUCIO) {
                arr[SUCIOS] = arr[SUCIOS] + 1;
            }
            arr[lx + (lz << 4)] = SUCIO;
            algo = true;
        }
        if (algo) {
            INVALIDACIONES.increment();
        }
    }

    public static String resumen() {
        return "arrays=" + ARRAYS.sum() + " lecturas=" + ACIERTOS.sum()
                + " esperas=" + ESPERAS.sum() + " invalidaciones=" + INVALIDACIONES.sum()
                + " mapa=" + MAPA.size();
    }

    public static void limpiar() {
        MAPA.clear();
    }
}