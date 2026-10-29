// [DELTA] (2026-10-28) - Module: neoforge
//
// PRODUCTOR UNICO. El principio que la campana entera estaba pidiendo a gritos.
//
// EL PROBLEMA (medido, 10 corridas): cada pieza que tocaba el vecindario volvia a CALCULAR lo que
// otro ya calculaba. Se arreglaba un consumidor y el coste saltaba al productor de turno:
//   - candado fuera      -> SS -69 % pero NOISE +125 % (coral sin amortizar)
//   - sombreado por chunk -> SR 0,122 -> 19,847 ms (163x, el 55,8 % del trabajo)
//   - pre-pase en SS      -> SR 2,111 ms (pre-pase y cubrir local produciendo lo mismo)
//   - reclamacion         -> el segundo SE IBA SIN EL DATO => parallelism 2,43 -> 1,15
// Eso no es una regresion detras de otra: es una CANTIDAD CONSERVADA. El dato del vecindario hay que
// producirlo UNA vez y repartirlo; mientras cada consumidor lo pida por su cuenta, el que lo produce
// paga por todos y el coste solo cambia de sitio.
//
// LA REGLA, en una linea: **un solo dueño por posicion; el que llega segundo ESPERA SU FUTURO, no
// calcula y no se va.**
//
//   putIfAbsent(pos, futuro) -> null  => soy el dueño: calculo y completo el futuro
//   putIfAbsent(pos, futuro) -> otro  => espero ese futuro y devuelvo SU resultado
//
// Y `publicar` mete en el mismo producto el resultado de un `STRUCTURE_STARTS` REAL (que vanilla ya
// calculo para su propio chunk): asi el SS de un chunk sirve a los 289 consumidores sin recalcular
// NADA. Eso es lo que elimina el desperdicio: de ~2.401 producciones se pasa a ~1.089 (una por
// posicion) y el halo es lo unico que hay que producir de verdad.
//
// LO QUE ESTO EXIGE A CAMBIO: el que espera bloquea su hilo de fase. Se paga porque el producto es
// barato (una produccion por posicion, para siempre) y porque el SS real lo alimenta sin coste
// extra. Si alguna vez se ve espera alta en la sonda, la respuesta NO es producir mas: es pedir con
// antelacion (recorrido por celda), no duplicar.
//
// Sonda: `organellium.estructuras.producto.sonda` publica aciertos/esperas/producidos. (^o^)
package team.visceral.organellium.worldgen.estructuras;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StartsProducto {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Producto");

    /** posicion -> futuro con los starts de ESE chunk. Un dueño por clave, para siempre. */
    private static final ConcurrentHashMap<net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level>,
            ConcurrentHashMap<Long, CompletableFuture<EstructurasIndice.Entrada[]>>> MAPA =
            new ConcurrentHashMap<>();

    /**
     * UNA TABLA POR DIMENSION, no una global.
     *
     * <p>POR QUE: la clave es solo la posicion del chunk y el chunk (0,0) existe en TODAS las
     * dimensiones. Con un mapa plano, el nether servia los starts del overworld (y al reves). Es un
     * fallo SILENCIOSO: no lanza, da estructuras equivocadas. `EstructurasIndice` ya lo hacia bien con
     * `POR_NIVEL` y el producto se escribio sin mirarlo. (x_x)</p>
     */
    private static ConcurrentHashMap<Long, CompletableFuture<EstructurasIndice.Entrada[]>> de(
            net.minecraft.server.level.ServerLevel nivel) {
        return MAPA.computeIfAbsent(nivel.dimension(), k -> new ConcurrentHashMap<>());
    }

    private static final LongAdder PRODUCIDOS = new LongAdder();
    private static final LongAdder PUBLICADOS = new LongAdder();
    private static final LongAdder ESPERAS = new LongAdder();
    private static final LongAdder ACIERTOS = new LongAdder();
    private static final LongAdder FALLOS = new LongAdder();
    private static final AtomicInteger AVISOS = new AtomicInteger();

    private StartsProducto() {
    }

    /**
     * El resultado de un `STRUCTURE_STARTS` REAL: se publica para que sirva a todos sus consumidores.
     *
     * <p>Si habia un futuro pendiente (alguien estaba produciendo en sombra esa misma posicion), se le
     * ENTREGA el valor real en vez de dejarlo producir: el trabajo ya esta hecho.</p>
     */
    public static void publicar(ServerLevel nivel, ChunkPos pos, EstructurasIndice.Entrada[] entradas) {
        long clave = pos.toLong();
        CompletableFuture<EstructurasIndice.Entrada[]> nuevo =
                CompletableFuture.completedFuture(entradas);
        CompletableFuture<EstructurasIndice.Entrada[]> previo = de(nivel).putIfAbsent(clave, nuevo);
        if (previo != null) {
            previo.complete(entradas);
        }
        PUBLICADOS.increment();
        EstructurasIndice.de(nivel).registrarEntradas(clave, entradas);
    }

    /**
     * Los starts de una posicion. El PRIMER llamante produce; el resto espera el mismo futuro.
     *
     * @return las entradas (posiblemente vacias), o `null` si la produccion fallo de verdad. (mu_mu)
     */
    public static EstructurasIndice.Entrada[] obtener(ServerLevel nivel, int x, int z) {
        long clave = ChunkPos.asLong(x, z);
        CompletableFuture<EstructurasIndice.Entrada[]> mio = new CompletableFuture<>();
        CompletableFuture<EstructurasIndice.Entrada[]> previo = de(nivel).putIfAbsent(clave, mio);
        if (previo != null) {
            ESPERAS.increment();
            try {
                return previo.join();
            } catch (Throwable ex) {
                FALLOS.increment();
                return null;
            }
        }
        // Soy el dueño de esta posicion: nadie mas la va a calcular.
        try {
            EstructurasIndice.Entrada[] entradas = producir(nivel, x, z);
            if (entradas == null) {
                de(nivel).remove(clave, mio);
                FALLOS.increment();
                return null;
            }
            PRODUCIDOS.increment();
            mio.complete(entradas);
            EstructurasIndice.de(nivel).registrarEntradas(clave, entradas);
            sonda();
            return entradas;
        } catch (Throwable ex) {
            de(nivel).remove(clave, mio);
            mio.completeExceptionally(ex);
            FALLOS.increment();
            if (AVISOS.incrementAndGet() <= 3) {
                LOGGER.warn("[producto] fallo produciendo starts en ({},{})", x, z, ex);
            }
            return null;
        }
    }

    /** Ya esta resuelto? (sin producir ni esperar: para decidir si vale la pena pedir). (o_-) */
    public static boolean listo(net.minecraft.server.level.ServerLevel nivel, int x, int z) {
        CompletableFuture<EstructurasIndice.Entrada[]> f = de(nivel).get(ChunkPos.asLong(x, z));
        return f != null && f.isDone();
    }

    /**
     * El unico productor. `ProtoChunk` desacoplado + `createStructures`: sin ChunkMap, sin ticket,
     * sin espera y sin bloquear el hilo principal.
     *
     * <p>Los tres hechos que lo hacen correcto estan verificados en el extracto: la altura sale del
     * RUIDO (`Structure.getCornerHeights`), el bioma de la fuente de biomas (`isValidBiome`) y el RNG
     * es posicional (`setLargeFeatureWithSalt`). El chunk no aporta ni un dato.</p>
     */
    private static EstructurasIndice.Entrada[] producir(ServerLevel nivel, int x, int z) {
        ChunkGenerator generador = nivel.getChunkSource().getGenerator();
        int antes = EstructurasIndice.de(nivel).registros();
        ProtoChunk proto = new ProtoChunk(new ChunkPos(x, z), UpgradeData.EMPTY, nivel,
                nivel.registryAccess().registryOrThrow(Registries.BIOME), null);
        generador.createStructures(
                nivel.registryAccess(),
                nivel.getChunkSource().getGeneratorState(),
                nivel.structureManager(),
                proto,
                nivel.getServer().getStructureManager());
        return EstructurasIndice.entradasDe(proto);
    }

    private static void sonda() {
        if (!Boolean.getBoolean("organellium.estructuras.producto.sonda")) {
            return;
        }
        long p = PRODUCIDOS.sum();
        if (p % 512 != 0) {
            return;
        }
        LOGGER.info("[producto] producidos={} publicados={} esperas={} aciertos={} fallos={} mapa={}",
                p, PUBLICADOS.sum(), ESPERAS.sum(), ACIERTOS.sum(), FALLOS.sum(), tamTotal());
    }

    /** Chunks publicados sumando TODAS las dimensiones (para la sonda y el resumen). (o_-) */
    private static int tamTotal() {
        int total = 0;
        for (var m : MAPA.values()) {
            total += m.size();
        }
        return total;
    }

    public static String resumen() {
        return "producidos=" + PRODUCIDOS.sum() + " publicados=" + PUBLICADOS.sum()
                + " esperas=" + ESPERAS.sum() + " fallos=" + FALLOS.sum() + " mapa=" + tamTotal();
    }

    // ------------------------------------------------------------------
    // PREFETCH: adelantar produccion. AHORA ES SEGURO porque hay UN dueño por posicion.
    //
    // Antes el pre-pase duplicaba (medido en G19: SR 0,804 -> 2,111 ms) porque nadie coordinaba.
    // Aqui los hilos adelantados solo llaman a `obtener`, y el producto garantiza una produccion por
    // posicion. Y no hay abrazo mortal posible: un hilo solo es dueño de UNA posicion a la vez (la
    // completa antes de pedir la siguiente), asi que no puede haber ciclo de esperas. (o_-)
    // ------------------------------------------------------------------

    private static final java.util.concurrent.atomic.AtomicBoolean PREFETCH =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static final AtomicInteger NOMBRE = new AtomicInteger();

    private static final java.util.concurrent.ExecutorService HILOS =
            java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "organellium-producto-" + NOMBRE.incrementAndGet());
                t.setDaemon(true);
                return t;
            });

    /** Adelanta la produccion de un cuadrado alrededor del centro. Una sola vez. (^o^) */
    public static void prefetch(ServerLevel nivel, int centroX, int centroZ) {
        int radio = Math.max(8, Integer.getInteger("organellium.estructuras.producto.radio", 24));
        prefetch(nivel, centroX, centroZ, radio);
    }

    /**
     * PASE PLANO POR AREA: produce los starts de TODO el cuadrado una vez, en paralelo y FUERA del
     * camino de fases.
     *
     * <p>POR QUE (medido en el gate de `docs/plans/estructuras-gpu.md` §9): lanzado desde el camino
     * caliente, cada chunk de SR pedia los ~17 vecinos nuevos de su anillo y los pagaba con un
     * `join()` DENTRO de la fase: **19,847 ms por chunk, 55,8 % del trabajo total**, con
     * `parallelism` ya ganado (+62 %). Los starts son PUROS (`createStructures` sobre un ProtoChunk
     * desacoplado), asi que nada impide producirlos todos antes de la ola. (x_x)</p>
     *
     * @return futuro que se completa cuando el cuadrado esta producido; ya completo si otro lo lanzo.
     */
    public static CompletableFuture<Void> prefetch(ServerLevel nivel, int centroX, int centroZ,
                                                   int radio) {
        if (!PREFETCH.compareAndSet(false, true)) {
            return CompletableFuture.completedFuture(null);
        }
        int hilos = Math.max(1, Math.min(6, Integer.getInteger("organellium.estructuras.producto.hilos", 4)));
        int ancho = 2 * radio + 1;
        CompletableFuture<?>[] partes = new CompletableFuture<?>[hilos];
        for (int i = 0; i < hilos; i++) {
            final int desde = centroX - radio + (int) ((long) ancho * i / hilos);
            final int hasta = centroX - radio + (int) ((long) ancho * (i + 1) / hilos) - 1;
            final int desdeZ = centroZ - radio;
            final int hastaZ = centroZ + radio;
            partes[i] = CompletableFuture.runAsync(() -> {
                for (int x = desde; x <= hasta; x++) {
                    for (int z = desdeZ; z <= hastaZ; z++) {
                        obtener(nivel, x, z);
                    }
                }
            }, HILOS);
        }
        LOGGER.info("[producto] PREFETCH lanzado radio={} hilos={} centro=({},{})",
                radio, hilos, centroX, centroZ);
        return CompletableFuture.allOf(partes);
    }

    /**
     * Bloquea hasta que el pase plano termine. Se llama ANTES de la ola, nunca dentro de una fase.
     *
     * <p>El coste es un arranque fijo (una vez) contra un pago por chunk durante toda la corrida:
     * 2.401 posiciones / 4 hilos contra 1.089 chunks x 19,8 ms. (o_-)</p>
     */
    public static boolean esperar(CompletableFuture<Void> futuro, long timeoutMs) {
        if (futuro == null) {
            return true;
        }
        long t0 = System.nanoTime();
        try {
            futuro.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            LOGGER.info("[producto] PASE PLANO listo en {} ms (producidos={} publicados={})",
                    (System.nanoTime() - t0) / 1_000_000L, PRODUCIDOS.sum(), PUBLICADOS.sum());
            return true;
        } catch (Throwable t) {
            LOGGER.warn("[producto] pase plano NO termino en {} ms ({}); la ola arranca igual",
                    timeoutMs, t.toString());
            return false;
        }
    }

    public static void limpiar() {
        MAPA.clear();
        PREFETCH.set(false);
    }
}