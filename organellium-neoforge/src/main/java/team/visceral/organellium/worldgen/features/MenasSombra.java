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

    /** [DELTA] Cuantas colocaciones se comparan en el modo pedido. (o_-) */
    public static boolean enDoPlace() {
        return EN_DOPLACE;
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

    private MenasSombra() {
    }

    // ------------------------------------------------------------------ clon del PRNG

    private static Field fDelegado;
    private static Field fGenerador;
    private static Field fLo;
    private static Field fHi;
    private static boolean reflexionLista;
    private static boolean reflexionRota;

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
                fDelegado = WorldgenRandom.class.getDeclaredField("randomSource");
                fDelegado.setAccessible(true);
                fGenerador = XoroshiroRandomSource.class
                        .getDeclaredField("randomNumberGenerator");
                fGenerador.setAccessible(true);
                fLo = Xoroshiro128PlusPlus.class.getDeclaredField("seedLo");
                fLo.setAccessible(true);
                fHi = Xoroshiro128PlusPlus.class.getDeclaredField("seedHi");
                fHi.setAccessible(true);
                reflexionLista = true;
            }
            Object delegado = fDelegado.get(wr);
            if (!(delegado instanceof XoroshiroRandomSource xor)) {
                return null;
            }
            Object gen = fGenerador.get(xor);
            long lo = fLo.getLong(gen);
            long hi = fHi.getLong(gen);
            return new WorldgenRandom(new XoroshiroRandomSource(lo, hi));
        } catch (Throwable t) {
            reflexionRota = true;
            org.slf4j.LoggerFactory.getLogger("Organellium/Menas")
                    .warn("[menas] sombra APAGADA: no se pudo clonar el RandomSource ({})",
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
        Foto f = new Foto();
        f.caja = Caja.de(cfg, origen);
        f.origen = origen.immutable();
        f.cfg = cfg;
        f.clon = clonar(rng);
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
        try (BulkSectionAccess bsaOraculo = new BulkSectionAccess(nivel)) {
            oraculo = MenaGenerador.place(f.cfg, clon, f.origen,
                    nivelOraculo(nivel, bsaOraculo));
        }
        // 4) comparar conjuntos (posicion + estado)
        Map<Long, BlockState> mio = new HashMap<>(16);
        for (MenaGenerador.Escritura e : oraculo) {
            mio.put(BlockPos.asLong(e.x(), e.y(), e.z()), e.estado());
        }
        COMPARADAS.incrementAndGet();
        boolean dif = false;
        String detalle = null;
        for (Map.Entry<Long, BlockState> e : mio.entrySet()) {
            BlockState v = vanilla.get(e.getKey());
            if (v != e.getValue()) {
                dif = true;
                detalle = "oraculo puso " + e.getValue() + " en " + pos(e.getKey())
                        + " y vanilla " + (v == null ? "NADA" : v.toString());
                break;
            }
        }
        if (!dif) {
            for (Long k : vanilla.keySet()) {
                if (!mio.containsKey(k)) {
                    dif = true;
                    detalle = "vanilla puso " + vanilla.get(k) + " en " + pos(k)
                            + " y el oraculo NADA";
                    break;
                }
            }
        }
        // [DELTA] (2026-11-12) `soloUno` = uno planto y el otro no. La primera version decia
        // `plantado != mio.isEmpty()`, que se incrementaba TAMBIEN cuando los dos plantaban
        // (un contador que miente es peor que no tenerlo). (x_x)
        if (plantado != !mio.isEmpty()) {
            SOLO_UNO.incrementAndGet();
        }
        if (dif) {
            DIFS.incrementAndGet();
            primera = "celda(" + (f.origen.getX() >> 4) + "," + (f.origen.getZ() >> 4)
                    + ") origen=" + f.origen.toShortString()
                    + " size=" + f.cfg.size + " celdas=" + f.celdas
                    + " vanilla=" + vanilla.size() + " oraculo=" + mio.size() + " :: " + detalle;
            if (AVISO.incrementAndGet() <= 5) {
                org.slf4j.LoggerFactory.getLogger("Organellium/Menas")
                        .warn("[menas] SOMBRA DIF {}", primera);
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
    }

    /** [DELTA] (2026-11-12) HEAD de `doPlace` (modo `doplace`). (o_-) */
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
        if (f.caja.y0() < nivel.getMinBuildHeight()
                || f.caja.y0() + f.caja.ny() > nivel.getMaxBuildHeight()) {
            SALTADAS.incrementAndGet();
            return;
        }
        f.estados = leer(nivel, f.caja);
        PILA_GORDA.get().push(f);
    }

    /** [DELTA] (2026-11-12) RETURN de `doPlace` (modo `doplace`): mismo procedimiento. (o_-) */
    public static void salirDoPlace(WorldGenLevel nivel, boolean plantado) {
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
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            oraculo = MenaGenerador.doPlace(nivelOraculo(nivel, bsa), clon, f.cfg,
                    f.d[0], f.d[1], f.d[2], f.d[3], f.d[4], f.d[5],
                    f.cotas[0], f.cotas[1], f.cotas[2], f.cotas[3], f.cotas[4]);
        }
        Map<Long, BlockState> mio = new HashMap<>(16);
        for (MenaGenerador.Escritura e : oraculo) {
            mio.put(BlockPos.asLong(e.x(), e.y(), e.z()), e.estado());
        }
        COMPARADAS.incrementAndGet();
        boolean dif = false;
        String detalle = null;
        for (Map.Entry<Long, BlockState> e : mio.entrySet()) {
            if (vanilla.get(e.getKey()) != e.getValue()) {
                dif = true;
                detalle = "oraculo " + e.getValue() + " en " + pos(e.getKey());
                break;
            }
        }
        if (!dif) {
            for (Long k : vanilla.keySet()) {
                if (!mio.containsKey(k)) {
                    dif = true;
                    detalle = "vanilla " + vanilla.get(k) + " en " + pos(k);
                    break;
                }
            }
        }
        if (plantado != !mio.isEmpty()) {
            SOLO_UNO.incrementAndGet();
        }
        if (dif) {
            DIFS.incrementAndGet();
            primera = "DOPLACE size=" + f.cfg.size
                    + " discard=" + f.cfg.discardChanceOnAirExposure
                    + " targets=" + f.cfg.targetStates.size()
                    + " cotas=" + f.cotas[0] + "," + f.cotas[1] + "," + f.cotas[2]
                    + " span=" + f.cotas[3] + "x" + f.cotas[4]
                    + " vanilla=" + vanilla.size() + " oraculo=" + mio.size()
                    + " :: " + detalle;
            if (AVISO.incrementAndGet() <= 5) {
                org.slf4j.LoggerFactory.getLogger("Organellium/Menas")
                        .warn("[menas] BISECT DIF {}", primera);
            }
        }
        escribir(nivel, celdas, despues, f.caja);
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
        if (!ON) {
            return "sombra=off";
        }
        return String.format(Locale.ROOT,
                "comparadas=%d difs=%d soloUno=%d saltadas=%d%s",
                COMPARADAS.get(), DIFS.get(), SOLO_UNO.get(), SALTADAS.get(),
                primera == null ? "" : " primera[" + primera + "]");
    }
}
