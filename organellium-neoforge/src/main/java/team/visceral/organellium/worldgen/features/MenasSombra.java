// [DELTA] (2026-11-12) - Module: neoforge
//
// SOMBRA DE LAS MENAS (ADR-0023, Fase 1): el oraculo `MenaGenerador` corre AL LADO de vanilla,
// sobre la misma colocacion, y se comparan las ESCRITURAS. Puerta `difs=0`.
//
// COMO SE HACE SIN ROMPER EL MUNDO:
//   1. en `place` HEAD: foto de la caja del filon (las cotas NO dependen del PRNG: solo de `size`
//      y el origen) con `BulkSectionAccess`, que es el MISMO camino de escritura que usa vanilla.
//   2. vanilla corre normal (no se cancela nada).
//   3. en `place` RETURN: se lee la caja, la diferencia contra la foto son las escrituras de
//      vanilla; se DESHACE vanilla escribiendo la foto.
//   4. se corre el oraculo con un CLON del `RandomSource` (vanilla ya consumio el suyo) leyendo el
//      mundo deshecho, con su overlay propio.
//   5. se comparan los dos conjuntos y se REPONE el resultado de vanilla.
//
// POR QUE UN CLON Y NO REPLAY DE SEMILLA: en `place` no hay `(seed, indice, paso)`; el clon se hace
// leyendo los dos longs de `Xoroshiro128PlusPlus` (mutables) y `new XoroshiroRandomSource(lo, hi)`,
// que es EXACTAMENTE el constructor que usa `XoroshiroRandomSource(long,long)`.
//
// SE ESCRIBE POR SECCION, NO POR `setBlock`: `WorldGenRegion.setBlock` dispara
// `onBlockStateChange` (heightmaps y luz) y el camino de vanilla NO; usar el mismo camino es lo que
// hace que la sombra no cambie el mundo ni los heightmaps que el propio `place` consulta.
//
// Kill switch: `-Dorganellium.menas.sombra=true` (default OFF => el mixin ni se aplica).
package team.visceral.organellium.worldgen.features;

import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.Xoroshiro128PlusPlus;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;

/**
 * [DELTA] (2026-11-12) La sombra: comparar el oraculo con vanilla, colocacion a colocacion.
 */
public final class MenasSombra {

    /** El interruptor. Con OFF el mixin no se aplica (coste cero, no "casi cero"). (o_-) */
    public static final boolean ON = Boolean.getBoolean("organellium.menas.sombra");

    /**
     * [DELTA] (2026-11-12) BISECT: `doplace` compara SOLO el walk (recibe los 5 dobles y las cotas
     * ya calculados por vanilla), asi que un `difs=0` ahi culpa a la CABECERA de `place` (los 3
     * sorteos y el bucle de `getHeight`) y un `difs>0` culpa al WALK. (o_-)
     */
    private static final boolean EN_DOPLACE =
            "doplace".equalsIgnoreCase(System.getProperty("organellium.menas.sombra.modo", "place"));

    /**
     * [DELTA] (2026-11-13) MODO `gpu`: NO compara nada. Solo mide CUANTO CUESTA el camino de la GPU
     * dentro del worldgen de verdad, con el coral ocupando el device. Es el numero que faltaba: el
     * A/B del 12-11 dijo que el camino GPU costaba mas de lo que ahorraba, pero sin decir cuanto era
     * despacho y cuanto era device. Aqui se mide el despacho in situ y NO se toca el mundo: la
     * cabeza del PRNG se lee ANTES de que vanilla lo consuma (el mismo `entrar`), la peticion se
     * construye y se entrega al despachador, y el resultado se TIRA. (o_o)
     */
    private static final boolean MODO_GPU =
            "gpu".equalsIgnoreCase(System.getProperty("organellium.menas.sombra.modo", "place"));

    /** Lo que cuesta el camino GPU in situ. Solo en modo `gpu`. (o_-) */
    private static final AtomicLong GPU_ENCARGOS = new AtomicLong();
    private static final AtomicLong GPU_VENAS = new AtomicLong();
    private static final AtomicLong GPU_CELDAS = new AtomicLong();
    private static final AtomicLong GPU_NS = new AtomicLong();
    private static final AtomicLong GPU_SIN_SOPORTE = new AtomicLong();
    private static final ThreadLocal<List<MenasGpu.Peticion>> GPU_LOTE =
            ThreadLocal.withInitial(ArrayList::new);

    /**
     * [DELTA] (2026-11-13) Modo `gpu`: una peticion por colocacion, entregada al despachador. Se
     * entrega de UNA en UNA a proposito: el que fusiona es el despachador, y asi se mide el
     * despachador de verdad, no un lote fabricado por el instrumento. (o_-)
     */
    private static void medirGpu(WorldGenLevel nivel, OreConfiguration cfg, RandomSource rng,
                                BlockPos origen) {
        long[] sem = semillaActual(rng);
        if (sem == null) {
            SALTADAS.incrementAndGet();
            return;
        }
        MenasGpu.Peticion p = MenasGpu.peticionDe(cfg, sem[0], sem[1], origen);
        // [DELTA] (2026-11-13) `peticionDe` devuelve null para las menas con
        // `discardChanceOnAirExposure`: el kernel no puede resolver el descarte por aire, asi que
        // esas van a la CPU. Se cuentan y NO entran al lote. (x_x)
        if (p == null) {
            GPU_SIN_SOPORTE.incrementAndGet();
            return;
        }
        List<MenasGpu.Peticion> lote = GPU_LOTE.get();
        lote.add(p);
        long t = System.nanoTime();
        List<int[]> res = MenasGpu.producir(lote, nivel.getMinBuildHeight(),
                nivel.getMaxBuildHeight());
        GPU_NS.addAndGet(System.nanoTime() - t);
        GPU_ENCARGOS.incrementAndGet();
        GPU_VENAS.addAndGet(lote.size());
        if (res != null) {
            for (int[] c : res) {
                if (c != null) {
                    GPU_CELDAS.addAndGet(c.length / MenasGpu.PASO_CELDA);
                }
            }
        }
        lote.clear();
    }

    /** [DELTA] Cuantas colocaciones se comparan en el modo pedido. (o_-) */
    public static boolean enDoPlace() {
        return EN_DOPLACE;
    }

    // ------------------------------------------------------------------ la puerta: decisiones

    /**
     * [DELTA] (2026-11-12) LA PUERTA, en su forma correcta: se compara la SECUENCIA DE DECISIONES
     * del predicado (`canPlaceOre` -> si/no), celda a celda y en orden.
     *
     * <p><b>Por que NO los cambios del mundo</b>: las venas `size=64` (diorita, granito,
     * andesita, toba) se escriben el MISMO estado unas a otras, y una escritura que no cambia
     * nada es INVISIBLE en un diff de estados. Eso fabrico "diferencias" que no existian y costo
     * tres corridas. La decision, ademas, es lo que gobierna el PRNG cuando
     * `discardChanceOnAirExposure > 0`, asi que es la comparacion fuerte. (x_x)</p>
     *
     * <p>Esta comprobado con dato: con la comparacion de estados el residuo era `404 / 49.169` y
     * las 404 eran de `size=64`; con la de decisiones, la secuencia sale IDENTICA (687 vs 687) y
     * la unica celda discrepante era `diorite` sobre `diorite`. (o_-)</p>
     */
    private static final ThreadLocal<Boolean> GRABANDO =
            ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** [DELTA] `(x, y, z, veredicto)` por cada celda que vanilla somete al predicado. (o_-) */
    private static final ThreadLocal<List<int[]>> DECISIONES =
            ThreadLocal.withInitial(ArrayList::new);

    /** [DELTA] Lo llama el gancho de `canPlaceOre`: la celda que vanilla acaba de decidir. (o_-) */
    public static void decisionVanilla(int x, int y, int z, boolean veredicto) {
        if (!GRABANDO.get()) {
            return;
        }
        DECISIONES.get().add(new int[]{x, y, z, veredicto ? 1 : 0});
    }

    /** Colocaciones comparadas. */
    public static final AtomicLong COMPARADAS = new AtomicLong();
    /** Colocaciones con alguna diferencia (el numero de la puerta: tiene que ser 0). */
    public static final AtomicLong DIFS = new AtomicLong();
    /** Colocaciones donde vanilla no escribio nada y el oraculo si, o al reves (§`fallos`). */
    public static final AtomicLong SOLO_UNO = new AtomicLong();
    /** Colocaciones que no se pudieron comparar (clon imposible, caja fuera del mundo...). */
    public static final AtomicLong SALTADAS = new AtomicLong();
    /** La primera diferencia, con su detalle, para el log. */
    private static volatile String primera;

    private static final AtomicLong AVISO = new AtomicLong();

    /**
     * [DELTA] (2026-11-12) Decisiones REALMENTE comparadas. Sin este contador, `difs=0` tambien
     * se obtiene si las dos secuencias van vacias: una puerta que no distingue "exacto" de "no
     * miro nada" no es una puerta. `resumen()` lo publica y el pregen avisa si sale 0. (x_x)
     */
    private static final AtomicLong DECISIONES_COMPARADAS = new AtomicLong();

    /** [DELTA] Un solo logger para todo el diagnostico de las menas. (o_-) */
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("Organellium/Menas");

    private MenasSombra() {
    }

    // ------------------------------------------------------------------ clon del PRNG

    private static Field fDelegado;
    private static Field fGenerador;
    private static Field fLo;
    private static Field fHi;
    private static boolean reflexionLista;
    private static boolean reflexionRota;

    /** [DELTA] La semilla cruda del ultimo `clonar` (lo, hi) para poder repetir el clon. (o_-) */
    private static final ThreadLocal<long[]> SEMILLA = ThreadLocal.withInitial(() -> new long[2]);

    /**
     * [DELTA] (2026-11-12) El estado CRUDO del Xoroshiro que hay dentro de un `WorldgenRandom`.
     * Lo usa `MenasGpu.peticionDe` para quedarse la semilla DESPUES de la cabecera de `place`
     * (es el mismo camino de reflexion que `clonar`, que ya esta probado). (o_-)
     */
    public static long[] semillaActual(RandomSource original) {
        if (reflexionRota || !(original instanceof WorldgenRandom wr)) {
            return new long[]{0L, 0L};
        }
        try {
            if (!reflexionLista) {
                inicializarReflexion();
            }
            Object delegado = fDelegado.get(wr);
            if (!(delegado instanceof XoroshiroRandomSource xor)) {
                return new long[]{0L, 0L};
            }
            Object gen = fGenerador.get(xor);
            return new long[]{fLo.getLong(gen), fHi.getLong(gen)};
        } catch (Throwable th) {
            reflexionRota = true;
            return new long[]{0L, 0L};
        }
    }

    /** [DELTA] La reflexion, en un sitio (la usan `clonar` y `semillaActual`). (o_-) */
    private static void inicializarReflexion() throws Exception {
        fDelegado = WorldgenRandom.class.getDeclaredField("randomSource");
        fDelegado.setAccessible(true);
        fGenerador = XoroshiroRandomSource.class.getDeclaredField("randomNumberGenerator");
        fGenerador.setAccessible(true);
        fLo = Xoroshiro128PlusPlus.class.getDeclaredField("seedLo");
        fLo.setAccessible(true);
        fHi = Xoroshiro128PlusPlus.class.getDeclaredField("seedHi");
        fHi.setAccessible(true);
        reflexionLista = true;
    }

    /** [DELTA] Un `RandomSource` nuevo con la semilla ya capturada, o null si no se pudo. (o_-) */
    private static RandomSource desdeSemilla(long[] sem) {
        return new WorldgenRandom(new XoroshiroRandomSource(sem[0], sem[1]));
    }

    /**
     * [DELTA] (2026-11-12) Un `RandomSource` con el MISMO estado que el que nos dan. Solo hace falta
     * para `WorldgenRandom` sobre `XoroshiroRandomSource` (es lo que usa el worldgen); cualquier
     * otra combinacion devuelve null y la colocacion se SALTA (se cuenta, no se finge).
     */
    public static RandomSource clonar(RandomSource original) {
        if (reflexionRota || !(original instanceof WorldgenRandom wr)) {
            return null;
        }
        try {
            if (!reflexionLista) {
                inicializarReflexion();
            }
            Object delegado = fDelegado.get(wr);
            if (!(delegado instanceof XoroshiroRandomSource xor)) {
                return null;
            }
            Object gen = fGenerador.get(xor);
            long lo = fLo.getLong(gen);
            long hi = fHi.getLong(gen);
            // [DELTA] Se devuelve tambien la SEMILLA cruda: el clon se CONSUME al correr el
            // oraculo y el diagnostico necesita un segundo clon del MISMO estado. (o_-)
            SEMILLA.get()[0] = lo;
            SEMILLA.get()[1] = hi;
            return new WorldgenRandom(new XoroshiroRandomSource(lo, hi));
        } catch (Throwable t) {
            reflexionRota = true;
            LOG.warn("[menas] sombra APAGADA: no se pudo clonar el RandomSource ({})",
                            t.toString());
            return null;
        }
    }

    // ------------------------------------------------------------------ la caja

    /** [DELTA] La caja del filon, calculada SIN tocar el PRNG (solo `size` y el origen). (o_-) */
    public record Caja(int x0, int y0, int z0, int nx, int ny, int nz) {

        public static Caja de(OreConfiguration cfg, BlockPos origen) {
            int size = cfg.size;
            float f1 = (float) size / 8.0F;
            int i = Mth.ceil(((float) size / 16.0F * 2.0F + 1.0F) / 2.0F);
            int ceilF1 = Mth.ceil(f1);
            int x0 = origen.getX() - ceilF1 - i;
            int y0 = origen.getY() - 2 - i;
            int z0 = origen.getZ() - ceilF1 - i;
            int j1 = 2 * (ceilF1 + i);
            int k1 = 2 * (2 + i);
            // [DELTA] MARGEN 2: `xHi = max(floor(ax+d9), xLo)` NO esta topado por la cota superior
            // (con i=0 puede pasarse 1). Margen 2 cubre el peor caso de los dos ejes. (x_x)
            return new Caja(x0 - 2, y0 - 2, z0 - 2, j1 + 5, k1 + 5, j1 + 5);
        }

        public int volumen() {
            return this.nx * this.ny * this.nz;
        }
    }

    // ------------------------------------------------------------------ la foto y la comparacion

    /** Una foto por hilo: el worldgen produce varias celdas a la vez. (o_-) */
    private static final ThreadLocal<Deque<Foto>> PILA = ThreadLocal.withInitial(ArrayDeque::new);

    private static final class Foto {
        Caja caja;
        BlockState[] estados;
        BlockPos origen;
        OreConfiguration cfg;
        /**
         * [DELTA] (2026-11-12) EL CLON SE HACE EN `entrar` (HEAD), NO EN `salir`: en el RETURN
         * vanilla YA consumio el stream y el clon arrancaria en una posicion posterior => otra
         * geometria. Fue exactamente el primer veredicto de la sombra: `vanilla=2 oraculo=2` en
         * celdas DISTINTAS (landmine). (x_x)
         */
        RandomSource clon;
        int celdas;
    }

    /** [DELTA] (2026-11-12) HEAD de `OreFeature.place`: guarda la foto de la caja. (o_-) */
    public static void entrar(WorldGenLevel nivel, OreConfiguration cfg, RandomSource rng,
                              BlockPos origen) {
        // [DELTA] (2026-11-13) El modo `gpu` no compara: mide y se va. Se corta ANTES de la foto
        // (leer la caja son 2 lecturas por colocacion) para no contaminar el numero. (o_-)
        if (MODO_GPU) {
            medirGpu(nivel, cfg, rng, origen);
            return;
        }
        Foto f = new Foto();
        f.caja = Caja.de(cfg, origen);
        f.origen = origen.immutable();
        f.cfg = cfg;
        f.clon = clonar(rng);
        // [DELTA] La PUERTA es la misma en los dos modos: secuencia de decisiones del predicado.
        // En `place` ademas cubre la CABECERA (los 4 sorteos y el bucle de `getHeight`), que es
        // lo unico que el modo `doplace` exoneraba. (o_-)
        GRABANDO.set(Boolean.TRUE);
        DECISIONES.get().clear();
        // [DELTA] Si la caja se sale del mundo, no se compara: se cuenta. (o_-)
        if (f.caja.y0() < nivel.getMinBuildHeight()
                || f.caja.y0() + f.caja.ny() > nivel.getMaxBuildHeight()) {
            SALTADAS.incrementAndGet();
            return;
        }
        f.estados = leer(nivel, f.caja);
        f.celdas = f.caja.volumen();
        PILA.get().push(f);
    }

    /** [DELTA] (2026-11-12) RETURN de `OreFeature.place`: diff, deshacer, oraculo, comparar, reponer. */
    public static void salir(WorldGenLevel nivel, boolean plantado) {
        List<int[]> deVanilla = GRABANDO.get() ? new ArrayList<>(DECISIONES.get()) : null;
        GRABANDO.set(Boolean.FALSE);
        Deque<Foto> pila = PILA.get();
        Foto f = pila.isEmpty() ? null : pila.peek();
        // [DELTA] Se empareja por caja: si la de arriba no es de esta llamada (el `entrar` se salto),
        // se descarta y no se compara. (o_-)
        if (f == null || f.estados == null) {
            return;
        }
        pila.pop();
        BlockState[] despues = leer(nivel, f.caja);
        if (despues == null) {
            SALTADAS.incrementAndGet();
            return;
        }
        // 1) escrituras de vanilla = lo que cambio
        Map<Long, BlockState> vanilla = new HashMap<>(16);
        // [DELTA] (2026-11-12) SE GUARDAN INDICES, NO POSICIONES: el orden de `leer` es
        // x-rapido, luego z, luego y (`idx = x + z*nx + y*nx*nz`). Re-decodificar la posicion y
        // volver a codificarla con otro orden fue un BUG del instrumento: deshacia celdas
        // equivocadas y el oraculo leia un mundo corrupto (5 "diferencias" que eran mias). (x_x)
        List<Integer> celdasVanilla = new ArrayList<>(16);
        for (int i = 0; i < f.estados.length; i++) {
            if (despues[i] != f.estados[i]) {
                int[] p = posDe(f.caja, i);
                vanilla.put(BlockPos.asLong(p[0], p[1], p[2]), despues[i]);
                celdasVanilla.add(i);
            }
        }
        // 2) DESHACER vanilla (por la misma via: la seccion)
        escribir(nivel, celdasVanilla, f.estados, f.caja);
        // 3) el oraculo, con el clon que se tomo ANTES de que vanilla consumiera el stream
        RandomSource clon = f.clon;
        if (clon == null) {
            escribir(nivel, celdasVanilla, despues, f.caja);   // reponer vanilla
            SALTADAS.incrementAndGet();
            return;
        }
        List<MenaGenerador.Escritura> oraculo;
        List<int[]> delOraculo = new ArrayList<>();
        MenaGenerador.GRABAR.set(delOraculo);
        try (BulkSectionAccess bsaOraculo = new BulkSectionAccess(nivel)) {
            oraculo = MenaGenerador.place(f.cfg, clon, f.origen,
                    nivelOraculo(nivel, bsaOraculo));
        } finally {
            MenaGenerador.GRABAR.remove();
        }
        // 4) comparar conjuntos (posicion + estado)
        Map<Long, BlockState> mio = new HashMap<>(16);
        for (MenaGenerador.Escritura e : oraculo) {
            mio.put(BlockPos.asLong(e.x(), e.y(), e.z()), e.estado());
        }
        COMPARADAS.incrementAndGet();
        if (deVanilla == null) {
            // [DELTA] Sin grabacion no se puede comparar: se cuenta, no se finge. (o_-)
            SALTADAS.incrementAndGet();
            escribir(nivel, celdasVanilla, despues, f.caja);
            return;
        }
        // [DELTA] LA PUERTA: la secuencia de DECISIONES del predicado, indice a indice, en vez de
        // los cambios del mundo (una escritura que no cambia nada es invisible y fabricaba
        // "diferencias" que no existian, todas en las venas `size=64`). `k < 0` = exactas. (x_x)
        int k = primeraDivergencia(deVanilla, delOraculo);
        boolean dif = k >= 0;
        DECISIONES_COMPARADAS.addAndGet(deVanilla.size());
        // [DELTA] `soloUno` = uno planto y el otro no. El `plantado` de vanilla cuenta
        // ESCRITURAS (aunque no cambien nada) y el del oraculo sale de las suyas: comparables. (o_-)
        if (plantado != !mio.isEmpty()) {
            SOLO_UNO.incrementAndGet();
        }
        if (dif) {
            DIFS.incrementAndGet();
            primera = "PLACE k=" + k + " size=" + f.cfg.size
                    + " discard=" + f.cfg.discardChanceOnAirExposure
                    + " targets=" + f.cfg.targetStates.size()
                    + " decisiones=" + deVanilla.size() + "/" + delOraculo.size()
                    + " :: ctx" + ventana(deVanilla, delOraculo, k);
            if (AVISO.incrementAndGet() <= 5) {
                LOG.warn("[menas] SOMBRA DIF {}", primera);
            }
        }
        // 5) REPONER lo que dejo vanilla
        escribir(nivel, celdasVanilla, despues, f.caja);
    }
    // ------------------------------------------------------------------ bisect: doPlace

    /** La foto del bisect: los argumentos CRUDOS de `doPlace`, ya calculados por vanilla. (o_-) */
    private static final ThreadLocal<Deque<FotoGorda>> PILA_GORDA =
            ThreadLocal.withInitial(ArrayDeque::new);

    private static final class FotoGorda {
        Caja caja;
        BlockState[] estados;
        double[] d;
        int[] cotas;
        OreConfiguration cfg;
        RandomSource clon;
        /** [DELTA] (lo, hi) del PRNG en el HEAD: el clon se consume, la semilla no. (o_-) */
        long[] semilla;
    }

    /**
     * [DELTA] (2026-11-12) HEAD de `doPlace` (modo `doplace`). Recibe los escalares YA calculados
     * por vanilla, asi que aisla el WALK de la cabecera de `place` (los 4 sorteos y el bucle de
     * `getHeight`). (o_-)
     */
    public static void entrarDoPlace(WorldGenLevel nivel, RandomSource rng, OreConfiguration cfg,
                                     double d0, double d1, double d2, double d3, double d4,
                                     double d5, int xMin, int yMin, int zMin, int xSpan,
                                     int ySpan) {
        FotoGorda f = new FotoGorda();
        // [DELTA] Mismo margen 2 que en `place`: `xHi` no esta topado por la cota superior. (o_-)
        f.caja = new Caja(xMin - 2, yMin - 2, zMin - 2, xSpan + 5, ySpan + 5, xSpan + 5);
        f.d = new double[]{d0, d1, d2, d3, d4, d5};
        f.cotas = new int[]{xMin, yMin, zMin, xSpan, ySpan};
        f.cfg = cfg;
        f.clon = clonar(rng);
        f.semilla = new long[]{SEMILLA.get()[0], SEMILLA.get()[1]};
        // [DELTA] La grabacion empieza ANTES de que vanilla recorra: el gancho de `canPlaceOre`
        // apunta lo que DECIDE vanilla, y eso solo pasa una vez. (o_-)
        GRABANDO.set(Boolean.TRUE);
        DECISIONES.get().clear();
        if (f.caja.y0() < nivel.getMinBuildHeight()
                || f.caja.y0() + f.caja.ny() > nivel.getMaxBuildHeight()) {
            SALTADAS.incrementAndGet();
            return;
        }
        f.estados = leer(nivel, f.caja);
        PILA_GORDA.get().push(f);
    }

    /** [DELTA] (2026-11-12) RETURN de `doPlace` (modo `doplace`): la misma puerta, solo el walk. (o_-) */
    public static void salirDoPlace(WorldGenLevel nivel, boolean plantado) {
        List<int[]> deVanilla = GRABANDO.get() ? new ArrayList<>(DECISIONES.get()) : null;
        GRABANDO.set(Boolean.FALSE);
        Deque<FotoGorda> pila = PILA_GORDA.get();
        FotoGorda f = pila.isEmpty() ? null : pila.peek();
        if (f == null || f.estados == null) {
            return;
        }
        pila.pop();
        BlockState[] despues = leer(nivel, f.caja);
        if (despues == null) {
            SALTADAS.incrementAndGet();
            return;
        }
        Map<Long, BlockState> vanilla = new HashMap<>(16);
        List<Integer> celdas = new ArrayList<>(16);
        for (int i = 0; i < f.estados.length; i++) {
            if (despues[i] != f.estados[i]) {
                int[] p = posDe(f.caja, i);
                vanilla.put(BlockPos.asLong(p[0], p[1], p[2]), despues[i]);
                celdas.add(i);
            }
        }
        escribir(nivel, celdas, f.estados, f.caja);
        RandomSource clon = f.clon;
        if (clon == null) {
            escribir(nivel, celdas, despues, f.caja);
            SALTADAS.incrementAndGet();
            return;
        }
        List<MenaGenerador.Escritura> oraculo;
        List<int[]> delOraculo = new ArrayList<>();
        MenaGenerador.GRABAR.set(delOraculo);
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            oraculo = MenaGenerador.doPlace(nivelOraculo(nivel, bsa), clon, f.cfg,
                    f.d[0], f.d[1], f.d[2], f.d[3], f.d[4], f.d[5],
                    f.cotas[0], f.cotas[1], f.cotas[2], f.cotas[3], f.cotas[4]);
        } finally {
            MenaGenerador.GRABAR.remove();
        }
        Map<Long, BlockState> mio = new HashMap<>(16);
        for (MenaGenerador.Escritura e : oraculo) {
            mio.put(BlockPos.asLong(e.x(), e.y(), e.z()), e.estado());
        }
        COMPARADAS.incrementAndGet();
        if (deVanilla == null) {
            SALTADAS.incrementAndGet();
            escribir(nivel, celdas, despues, f.caja);
            return;
        }
        // [DELTA] LA PUERTA: la secuencia de DECISIONES, indice a indice. `k < 0` = exactas.
        int k = primeraDivergencia(deVanilla, delOraculo);
        boolean dif = k >= 0;
        DECISIONES_COMPARADAS.addAndGet(deVanilla.size());
        if (plantado != !mio.isEmpty()) {
            SOLO_UNO.incrementAndGet();
        }
        if (dif) {
            DIFS.incrementAndGet();
            primera = "DOPLACE k=" + k + " size=" + f.cfg.size
                    + " discard=" + f.cfg.discardChanceOnAirExposure
                    + " targets=" + f.cfg.targetStates.size()
                    + " cotas=" + f.cotas[0] + "," + f.cotas[1] + "," + f.cotas[2]
                    + " span=" + f.cotas[3] + "x" + f.cotas[4]
                    + " decisiones=" + deVanilla.size() + "/" + delOraculo.size()
                    + " :: ctx" + ventana(deVanilla, delOraculo, k);
            if (AVISO.incrementAndGet() <= 5) {
                LOG.warn("[menas] BISECT DIF {}", primera);
            }
        }
        escribir(nivel, celdas, despues, f.caja);
    }

    // ------------------------------------------------------------------ comparacion de secuencias

    /**
     * [DELTA] (2026-11-12) El indice de la PRIMERA divergencia entre las dos secuencias de
     * decisiones, o -1 si son iguales (incluida la longitud). (o_-)
     */
    private static int primeraDivergencia(List<int[]> a, List<int[]> b) {
        int n = Math.min(a.size(), b.size());
        for (int i = 0; i < n; i++) {
            int[] p = a.get(i);
            int[] q = b.get(i);
            if (p[0] != q[0] || p[1] != q[1] || p[2] != q[2] || p[3] != q[3]) {
                return i;
            }
        }
        return a.size() == b.size() ? -1 : n;
    }

    /** [DELTA] La ventana de 5 entradas alrededor de `k`, para el log. (^o^) */
    private static String ventana(List<int[]> a, List<int[]> b, int k) {
        StringBuilder sb = new StringBuilder();
        int n = Math.min(a.size(), b.size());
        for (int i = Math.max(0, k - 2); i <= Math.min(n - 1, k + 2); i++) {
            int[] p = a.get(i);
            int[] q = b.get(i);
            sb.append(" [").append(i).append("] van=").append(p[0]).append(',').append(p[1])
                    .append(',').append(p[2]).append('=').append(p[3])
                    .append(" ora=").append(q[0]).append(',').append(q[1]).append(',')
                    .append(q[2]).append('=').append(q[3]);
        }
        if (k >= n) {
            int[] p = k < a.size() ? a.get(k) : null;
            int[] q = k < b.size() ? b.get(k) : null;
            sb.append(" [falta] van=").append(p == null ? "-" : p[0] + "," + p[1] + "," + p[2])
                    .append(" ora=").append(q == null ? "-" : q[0] + "," + q[1] + "," + q[2]);
        }
        return sb.toString();
    }
    // ------------------------------------------------------------------ utilidades

    /**
     * [DELTA] El `Nivel` del oraculo: **el MISMO `BulkSectionAccess` que usa vanilla**.
     *
     * <p>POR QUE NO `WorldGenRegion.getBlockState`: son DOS caminos distintos. El de vanilla va
     * directo a la seccion (`getSection` + `getBlockState` relativo); el de la region pasa por la
     * cadena de estado de chunk (`chessboardDistance`, `directDependencies`, `cache.get`,
     * `getChunkIfPresentUnchecked`). En una vena grande (`size=64`, caja de 31 bloques) que cruza
     * chunks, los dos caminos pueden ver secciones distintas y el oraculo diverge. Fue el residuo
     * que dejo la primera pasada de la sombra: 414 de 49.646 (0,8 %), TODAS en `size=64`. (x_x)</p>
     */
    private static MenaGenerador.Nivel nivelOraculo(WorldGenLevel nivel, BulkSectionAccess bsa) {
        return new MenaGenerador.Nivel() {
            @Override
            public BlockState bloque(int x, int y, int z) {
                return bsa.getBlockState(new BlockPos(x, y, z));
            }

            @Override
            public int alturaOceano(int x, int z) {
                return nivel.getHeight(
                        net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR_WG, x, z);
            }

            @Override
            public boolean fueraDeAltura(int y) {
                return nivel.isOutsideBuildHeight(y);
            }

            @Override
            public boolean puedoEscribir(int x, int y, int z) {
                return nivel.ensureCanWrite(new BlockPos(x, y, z));
            }
        };
    }

    private static BlockState[] leer(WorldGenLevel nivel, Caja caja) {
        BlockState[] out = new BlockState[caja.volumen()];
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            int i = 0;
            for (int y = 0; y < caja.ny(); y++) {
                for (int z = 0; z < caja.nz(); z++) {
                    for (int x = 0; x < caja.nx(); x++, i++) {
                        out[i] = bsa.getBlockState(
                                new BlockPos(caja.x0() + x, caja.y0() + y, caja.z0() + z));
                    }
                }
            }
        } catch (Throwable t) {
            return null;
        }
        return out;
    }

    /** [DELTA] Repone estados por la SECCION, que es la via de vanilla (sin heightmaps ni luz). (o_-) */
    private static void escribir(WorldGenLevel nivel, List<Integer> celdas, BlockState[] estados,
                                 Caja caja) {
        if (celdas.isEmpty()) {
            return;
        }
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            for (int idx : celdas) {
                int i = idx;
                int[] p = posDe(caja, idx);
                BlockPos pos = new BlockPos(p[0], p[1], p[2]);
                LevelChunkSection sec = bsa.getSection(pos);
                if (sec == null) {
                    continue;
                }
                sec.setBlockState(net.minecraft.core.SectionPos.sectionRelative(p[0]),
                        net.minecraft.core.SectionPos.sectionRelative(p[1]),
                        net.minecraft.core.SectionPos.sectionRelative(p[2]),
                        estados[i], false);
            }
        } catch (Throwable t) {
            // la sombra nunca rompe el worldgen
        }
    }

    private static int[] posDe(Caja caja, int idx) {
        int x = idx % caja.nx();
        int z = (idx / caja.nx()) % caja.nz();
        int y = idx / (caja.nx() * caja.nz());
        return new int[]{caja.x0() + x, caja.y0() + y, caja.z0() + z};
    }

    private static String pos(long clave) {
        return "(" + BlockPos.getX(clave) + "," + BlockPos.getY(clave) + ","
                + BlockPos.getZ(clave) + ")";
    }

    /** [DELTA] (2026-11-12) El veredicto, para el log del pregen. (o_-) */
    public static String resumen() {
        if (MODO_GPU) {
            long enc = GPU_ENCARGOS.get();
            long ven = GPU_VENAS.get();
            long ns = GPU_NS.get();
            return String.format(java.util.Locale.ROOT,
                    "sombra=gpu encargos=%d venas=%d celdas=%d esperaMs=%.1f"
                            + " msPorEncargo=%.3f msPorVena=%.3f sinSoporte=%d",
                    enc, ven, GPU_CELDAS.get(), ns / 1.0e6,
                    enc == 0L ? 0.0 : ns / 1.0e6 / enc, ven == 0L ? 0.0 : ns / 1.0e6 / ven,
                    GPU_SIN_SOPORTE.get());
        }
        if (!ON) {
            return "sombra=off";
        }
        // [DELTA] (2026-11-12) UNA PUERTA QUE NO COMPARA NADA NO ES UNA PUERTA: si se compararon
        // colocaciones pero CERO decisiones, el `difs=0` es humo y se dice en voz alta. Es la
        // version menas de la puerta que comparaba `MIN_VALUE` con `MIN_VALUE`. (x_x)
        boolean vacia = COMPARADAS.get() > 1000L && DECISIONES_COMPARADAS.get() == 0L;
        return String.format(Locale.ROOT,
                "comparadas=%d difs=%d soloUno=%d saltadas=%d decisiones=%d%s%s",
                COMPARADAS.get(), DIFS.get(), SOLO_UNO.get(), SALTADAS.get(), DECISIONES_COMPARADAS.get(),
                vacia ? " PUERTA-VACIA(FALLO)" : "",
                primera == null ? "" : " primera[" + primera + "]");
    }
}
