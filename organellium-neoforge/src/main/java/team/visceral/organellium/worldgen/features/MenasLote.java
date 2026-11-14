// [DELTA] (2026-11-12) - Module: neoforge
//
// EL ENGANCHE DE LAS MENAS AL WORLDGEN (ADR-0023, Fase 2 paso 2).
//
// QUE HACE: intercepta `OreFeature.place`, se queda la vena y CANCELA vanilla (su `doPlace` es la
// geometria, que ahora la hace el device); al terminar la FEATURE, despacha el lote entero en UN
// envio y aplica las celdas con el predicado de vanilla (`OreFeature.canPlaceOre`) y la misma via de
// escritura (`LevelChunkSection.setBlockState`, o sea sin heightmaps ni luz).
//
// POR QUE SE ACUMULA HASTA EL FINAL DE LA FEATURE Y NO SE DESPACHA POR VENA:
//   - un despacho por vena son ~32.000 por pregen r8 y el coste fijo por despacho se come el ahorro;
//   - y el ORDEN se conserva igual: se vacia en el HEAD y en el RETURN de
//     `PlacedFeature.placeWithContext`, que es exactamente "una feature en un chunk". Dentro de una
//     feature solo corren sus propias colocaciones (los modificadores leen heightmaps, y una vena NO
//     toca el heightmap), asi que aplicar sus venas unas detras de otras al final da el mismo mundo
//     que aplicarlas segun se calculan. Entre features se vacia, asi que no hay reordenacion.
//
// CONTRATO: si no hay device, si el kernel declina una vena o si el programa no compila, esa vena se
// recalcula con el oraculo CPU (`MenaGenerador`). El respaldo no es un extra, es la compatibilidad.
//
// LO QUE NO ENTRA: `discardChanceOnAirExposure > 0` (su PRNG depende de los datos) y `size > 64`.
// Esas venas las hace vanilla, sin tocar nada.
//
// Kill switch: `-Dorganellium.menas.gpu=true`. Con la bandera apagada el mixin NI SE APLICA.
package team.visceral.organellium.worldgen.features;

import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BulkSectionAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.OreFeature;
import net.minecraft.world.level.levelgen.feature.configurations.OreConfiguration;

public final class MenasLote {

    /** El interruptor. Con OFF el mixin no se aplica (coste cero, no "casi cero"). (o_-) */
    public static final boolean ON = Boolean.getBoolean("organellium.menas.gpu");

    /**
     * [DELTA] (2026-11-12) LA PUERTA DEL ENGANCHE: con esto puesto, cada vena compara lo que el
     * camino GPU APLICO contra lo que el oraculo CPU habria escrito, y cuenta las diferencias.
     *
     * <p>Se calcula el oraculo ANTES de aplicar (lee el mundo de antes) y se compara con las
     * escrituras que `aplicarCeldas` hizo de verdad: mide el dano del enganche -lectura de la
     * seccion, orden, `ensureCanWrite`, predicado- sin depender de como se serialice el mundo. El
     * oraculo ya esta probado contra vanilla (`difs=0` sobre 1.561.044 decisiones), asi que
     * "GPU == oraculo" implica "GPU == vanilla". (x_x)</p>
     */
    public static final boolean VERIFICAR = Boolean.getBoolean("organellium.menas.gpu.verificar");

    private static final java.util.concurrent.atomic.AtomicLong VERIFICADAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong DIFS =
            new java.util.concurrent.atomic.AtomicLong();
    private static volatile String primeraDif;

    /** El array de radios del kernel es de 64; por encima de eso la vena va en CPU. (o_-) */
    public static final int SIZE_MAX = 64;

    /**
     * [DELTA] (2026-11-13) EXPERIMENTO DEL COSTE: una entrega por CHUNK en vez de una por FEATURE.
     *
     * <p><b>QUE MIDE</b>: el desglose del 13-11 dice que el camino paga 15,1 esperas al device por
     * chunk a 0,31-0,39 ms cada una (5,5-5,9 ms) contra ~3,7 ms de geometria ahorrada. La curva
     * medida dice que 80 venas en UNA sumision cuestan 0,12-0,13 ms, o sea que el coste esta en el
     * NUMERO de esperas, no en el trabajo. Con esta bandera el lote crese hasta el final de
     * `applyBiomeDecoration`: 1 espera por chunk.
     *
     * <p><b>LO QUE CUESTA, y es de verdad</b>: se aplica DETRAS de features que no son menas, o sea
     * que el mundo cambia respecto a vanilla donde una mena y otra feature se pisan (es el limite
     * que el ADR-0023 acepta con clave de orden, el modelo de Polisoma). Es un experimento de
     * COSTE, no de correccion: la correccion la dara el `atomic_max` por celda. (o_o)
     */
    public static final boolean POR_CHUNK =
            team.visceral.organellium.glue.config.OrganelliumFlags
                    .getBoolean("organellium.menas.porChunk", false);

    /** [DELTA] El vaciado por feature: no hace nada en el modo por chunk. (o_-) */
    public static void volcarPorFeature(WorldGenLevel nivel) {
        if (!POR_CHUNK) {
            volcar(nivel);
        }
    }

    /** [DELTA] El vaciado por chunk: no hace nada en el modo por feature. (o_-) */
    public static void volcarPorChunk() {
        if (!POR_CHUNK) {
            return;
        }
        // el nivel lo guarda `ofrecer`; puede venir de otro hilo, por eso no se pide aqui
        volcar(null);
    }

    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger("Organellium/Menas");

    /**
     * [DELTA] El azar que se le pasa a `canPlaceOre`. Con `discard == 0` NO se usa (el predicado es
     * solo `target.test`), y las venas con `discard > 0` no entran aqui. Se documenta porque ver un
     * `RandomSource` que no se consume es raro de leer. (o_-)
     */
    private static final ThreadLocal<RandomSource> AZAR =
            ThreadLocal.withInitial(RandomSource::create);

    private MenasLote() {
    }

    /** Lo que se acumula por hilo: el worldgen produce varias celdas a la vez. (o_-) */
    private static final class Pendiente {
        WorldGenLevel nivel;
        final List<MenasGpu.Peticion> peticiones = new ArrayList<>();
        final List<OreConfiguration> configs = new ArrayList<>();
        final List<BlockPos> origenes = new ArrayList<>();
        final List<long[]> semillas = new ArrayList<>();
    }

    private static final ThreadLocal<Pendiente> LOTE = ThreadLocal.withInitial(Pendiente::new);

    // [DELTA] (2026-11-13) EL DESGLOSE DEL COSTE, que es lo que faltaba desde el 12-11: cuanto de
    // la penalizacion es DESPACHO y cuanto es APLICACION. Sin esto el A/B dice "no paga" y no
    // dice donde. `MenasGpu.esperaMs` ya mide la llamada; aqui se mide el otro lado. (o_-)
    private static final java.util.concurrent.atomic.AtomicLong NS_APLICAR =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong NS_ORACULO =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VOLCADOS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong VENAS =
            new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong EN_CPU =
            new java.util.concurrent.atomic.AtomicLong();

    /**
     * [DELTA] (2026-11-12) HEAD de `OreFeature.place`: si la vena puede ir al device, se apunta y
     * devuelve `true` para que el mixin CANCELE vanilla. `false` = la vena se hace como siempre.
     */
    public static boolean ofrecer(WorldGenLevel nivel, OreConfiguration cfg, RandomSource rng,
                                  BlockPos origen) {
        if (!ON || cfg == null || cfg.targetStates.isEmpty()) {
            return false;
        }
        // [DELTA] (2026-11-13) Los dos casos que el kernel no puede reproducir: el PRNG dependiente
        // de datos del air-check, y el tamano que no cabe en el array de radios. Y si la vena NO se
        // toma, HAY QUE VACIAR ANTES: vanilla va a escribir AQUI MISMO, y si el lote pendiente se
        // aplicara despues, sus escrituras quedarian por detras de las de vanilla en esta vena. (x_x)
        // [DELTA] (2026-11-13) EXCEPTO en el modo por chunk, donde el reordenamiento ya esta aceptado:
        // estas son ~21 % de las colocaciones (`sinSoporte=5038` de 24.144 medido) y cada una VACIABA
        // el lote, o sea que la "entrega unica" eran 6,2 por chunk y no una. Aqui estaba la palanca. (o_o)
        if (cfg.discardChanceOnAirExposure > 0.0F || cfg.size > SIZE_MAX) {
            if (!POR_CHUNK) {
                volcar(nivel);
            }
            return false;
        }
        // [DELTA] La semilla ANTES de tocar nada: es la que necesita el respaldo CPU. (o_-)
        long[] antes = MenasSombra.semillaActual(rng);

        // [DELTA] La cabecera GASTA EL STREAM REAL, igual que vanilla: sus 1 float + 2 nextInt(3)
        // son parte del estado compartido con los modificadores de las colocaciones siguientes. (x_x)
        MenasGpu.Peticion p = MenasGpu.cabecera(cfg, rng, origen);

        // [DELTA] El bucle de `getHeight` de vanilla, que NO consume PRNG: si ninguna columna de la
        // caja llega a la altura del filon, vanilla devuelve false SIN tocar el walk. Aqui se
        // devuelve true igual (se cancela: la cabecera ya se gasto, dejar que vanilla la repita
        // descuadraria el stream) pero la vena NO se encola. (o_-)
        if (!alcanzaAltura(nivel, p)) {
            return true;
        }

        // [DELTA] Y el walk gasta `size` nextDouble. Sin esto, la colocacion siguiente sortea otra
        // posicion y el yacimiento entero se mueve. (x_x)
        MenasGpu.walk(rng, cfg.size);

        Pendiente l = LOTE.get();
        l.nivel = nivel;
        l.peticiones.add(p);
        l.configs.add(cfg);
        l.origenes.add(origen.immutable());
        l.semillas.add(antes);
        return true;
    }

    /** [DELTA] El bucle de `getHeight(OCEAN_FLOOR_WG)` de `place`, literal. (o_-) */
    private static boolean alcanzaAltura(WorldGenLevel nivel, MenasGpu.Peticion p) {
        int xMin = p.xMin();
        int zMin = p.zMin();
        int span = p.xSpan();
        int tope = p.yMin();
        for (int x = xMin; x <= xMin + span; x++) {
            for (int z = zMin; z <= zMin + span; z++) {
                if (tope <= nivel.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * [DELTA] (2026-11-12) Vacia el lote: UN despacho y aplicacion en orden. Se llama en el HEAD y
     * en el RETURN de `PlacedFeature.placeWithContext`; en el HEAD no hace nada si no hay nada
     * pendiente (una feature no puede anidar a otra). (^o^)
     */
    public static void volcar(WorldGenLevel nivel) {
        Pendiente l = LOTE.get();
        if (l.peticiones.isEmpty()) {
            return;
        }
        // [DELTA] Se copia y se limpia ANTES de aplicar: si la aplicacion lanza (o si el device se
        // cae), el lote no se queda con venas a medias para la feature siguiente. (x_x)
        List<MenasGpu.Peticion> peticiones = new ArrayList<>(l.peticiones);
        List<OreConfiguration> configs = new ArrayList<>(l.configs);
        List<BlockPos> origenes = new ArrayList<>(l.origenes);
        List<long[]> semillas = new ArrayList<>(l.semillas);
        l.peticiones.clear();
        l.configs.clear();
        l.origenes.clear();
        l.semillas.clear();
        WorldGenLevel nv = l.nivel != null ? l.nivel : nivel;

        // [DELTA] (2026-11-13) POR EL DESPACHADOR, no directo: con OCHO hilos de worldgen cada uno
        // pagaba el cerrojo de proceso del ICD por su cuenta (medido en MenasGpuParityTest: el
        // throughput AGREGADO de 8 hilos era el de UNO). `producir` fusiona los encargos de todos
        // los hilos en una sumision: 3,2-3,7x menos coste por despacho. (^o^)
        List<int[]> celdas = MenasGpu.producir(peticiones, nv.getMinBuildHeight(),
                nv.getMaxBuildHeight());

        VOLCADOS.incrementAndGet();
        VENAS.addAndGet(peticiones.size());
        long tAplicar = System.nanoTime();
        for (int i = 0; i < peticiones.size(); i++) {
            OreConfiguration cfg = configs.get(i);
            int[] c = celdas == null ? null : celdas.get(i);
            if (c == null) {
                // [DELTA] Respaldo: la vena que el device no pudo (o no quiso) hacer, con el
                // oraculo de la CPU. Mismo camino de escritura, mismo resultado. (o_-)
                EN_CPU.incrementAndGet();
                long tOra = System.nanoTime();
                aplicarOraculo(nv, cfg, origenes.get(i), semillas.get(i));
                NS_ORACULO.addAndGet(System.nanoTime() - tOra);
            } else if (VERIFICAR) {
                // [DELTA] El oraculo PRIMERO: lee el mundo de antes de aplicar esta vena, que es
                // lo que veria vanilla. Despues se aplica y se comparan las dos listas. (x_x)
                List<MenaGenerador.Escritura> esperadas =
                        oraculoEscrituras(nv, cfg, origenes.get(i), semillas.get(i));
                List<MenaGenerador.Escritura> hechas = aplicarCeldas(nv, cfg, c, true);
                comparar(esperadas, hechas, i);
            } else {
                aplicarCeldas(nv, cfg, c, false);
            }
        }
        NS_APLICAR.addAndGet(System.nanoTime() - tAplicar);
    }

    // ------------------------------------------------------------------ la aplicacion

    /**
     * [DELTA] (2026-11-12) El bucle interior de `OreFeature.doPlace`, literal: `ensureCanWrite` ->
     * seccion -> leer -> `canPlaceOre` por target -> `setBlockState`. Las celdas vienen del kernel
     * en el orden del recorrido, que es el que vanilla aplicaria. (o_-)
     */
    private static List<MenaGenerador.Escritura> aplicarCeldas(WorldGenLevel nivel,
                                                              OreConfiguration cfg, int[] celdas,
                                                              boolean recoger) {
        List<MenaGenerador.Escritura> hechas =
                recoger ? new ArrayList<>(celdas.length / 3) : null;
        if (celdas.length == 0) {
            return hechas;
        }
        RandomSource azar = AZAR.get();
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            for (int i = 0; i < celdas.length; i += 3) {
                m.set(celdas[i], celdas[i + 1], celdas[i + 2]);
                if (!nivel.ensureCanWrite(m)) {
                    continue;
                }
                LevelChunkSection sec = bsa.getSection(m);
                if (sec == null) {
                    continue;
                }
                int rx = SectionPos.sectionRelative(m.getX());
                int ry = SectionPos.sectionRelative(m.getY());
                int rz = SectionPos.sectionRelative(m.getZ());
                BlockState actual = sec.getBlockState(rx, ry, rz);
                for (OreConfiguration.TargetBlockState t : cfg.targetStates) {
                    if (OreFeature.canPlaceOre(actual, bsa::getBlockState, azar, cfg, t, m)) {
                        sec.setBlockState(rx, ry, rz, t.state, false);
                        if (hechas != null) {
                            hechas.add(new MenaGenerador.Escritura(m.getX(), m.getY(), m.getZ(),
                                    t.state));
                        }
                        break;
                    }
                }
            }
        }
        return hechas;
    }

    /** [DELTA] Las escrituras que el oraculo habria hecho en esta vena (no las aplica). (o_-) */
    private static List<MenaGenerador.Escritura> oraculoEscrituras(WorldGenLevel nivel,
                                                                  OreConfiguration cfg,
                                                                  BlockPos origen,
                                                                  long[] semilla) {
        RandomSource rng = new WorldgenRandom(new XoroshiroRandomSource(semilla[0], semilla[1]));
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            return MenaGenerador.place(cfg, rng, origen, nivelOraculo(nivel, bsa));
        }
    }

    /** [DELTA] (2026-11-12) La comparacion de la puerta: conjunto de (posicion, estado). (x_x) */
    private static void comparar(List<MenaGenerador.Escritura> esperadas,
                                 List<MenaGenerador.Escritura> hechas, int vena) {
        VERIFICADAS.incrementAndGet();
        java.util.Map<Long, BlockState> esp = new java.util.HashMap<>(esperadas.size() * 2);
        for (MenaGenerador.Escritura e : esperadas) {
            esp.put(BlockPos.asLong(e.x(), e.y(), e.z()), e.estado());
        }
        String detalle = null;
        int difs = Math.abs(esp.size() - hechas.size());
        for (MenaGenerador.Escritura h : hechas) {
            BlockState v = esp.remove(BlockPos.asLong(h.x(), h.y(), h.z()));
            if (v == null) {
                if (detalle == null) {
                    detalle = "aplico de mas en " + h.x() + "," + h.y() + "," + h.z();
                }
                difs++;
            } else if (v != h.estado()) {
                if (detalle == null) {
                    detalle = "estado distinto en " + h.x() + "," + h.y() + "," + h.z();
                }
                difs++;
            }
        }
        if (!esp.isEmpty() && detalle == null) {
            detalle = "faltaron " + esp.size() + " celdas";
        }
        if (difs > 0) {
            DIFS.incrementAndGet();
            if (primeraDif == null) {
                primeraDif = "vena " + vena + ": " + difs + " difs, " + detalle;
                LOG.warn("[menas] ENGANCHE DIF {}", primeraDif);
            }
        }
    }

    /** [DELTA] La vena por el oraculo CPU: calcular sus escrituras y aplicarlas. (o_-) */
    private static void aplicarOraculo(WorldGenLevel nivel, OreConfiguration cfg, BlockPos origen,
                                       long[] semilla) {
        RandomSource rng = new WorldgenRandom(new XoroshiroRandomSource(semilla[0], semilla[1]));
        List<MenaGenerador.Escritura> escrituras;
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            escrituras = MenaGenerador.place(cfg, rng, origen, nivelOraculo(nivel, bsa));
        } catch (Throwable t) {
            LOG.warn("[menas] el respaldo CPU fallo en {} ({})", origen, t.toString());
            return;
        }
        if (escrituras.isEmpty()) {
            return;
        }
        BlockPos.MutableBlockPos m = new BlockPos.MutableBlockPos();
        try (BulkSectionAccess bsa = new BulkSectionAccess(nivel)) {
            for (MenaGenerador.Escritura e : escrituras) {
                m.set(e.x(), e.y(), e.z());
                LevelChunkSection sec = bsa.getSection(m);
                if (sec == null) {
                    continue;
                }
                sec.setBlockState(SectionPos.sectionRelative(m.getX()),
                        SectionPos.sectionRelative(m.getY()),
                        SectionPos.sectionRelative(m.getZ()), e.estado(), false);
            }
        }
    }

    /** [DELTA] Lo que el oraculo necesita del mundo real, con el MISMO `BulkSectionAccess`. (o_-) */
    private static MenaGenerador.Nivel nivelOraculo(WorldGenLevel nivel, BulkSectionAccess bsa) {
        return new MenaGenerador.Nivel() {
            @Override
            public BlockState bloque(int x, int y, int z) {
                return bsa.getBlockState(new BlockPos(x, y, z));
            }

            @Override
            public int alturaOceano(int x, int z) {
                return nivel.getHeight(Heightmap.Types.OCEAN_FLOOR_WG, x, z);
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

    /** [DELTA] (2026-11-12) El veredicto para el log del pregen. (o_-) */
    public static String resumen() {
        if (!ON) {
            return "menasGpu=off";
        }
        return String.format(java.util.Locale.ROOT,
                "menasGpu=on despachos=%d celdas=%d declinadas=%d esperaMs=%d leidosKB=%d"
                        + " verificadas=%d difs=%d%s",
                MenasGpu.despachos(), MenasGpu.celdas(), MenasGpu.declinadas(),
                MenasGpu.esperaMs(), MenasGpu.leerBytes() / 1024L,
                VERIFICADAS.get(), DIFS.get(),
                primeraDif == null ? "" : " primera[" + primeraDif + "]")
                + String.format(java.util.Locale.ROOT,
                " volcados=%d venas=%d enCpu=%d aplicarMs=%d oraculoMs=%d %s",
                VOLCADOS.get(), VENAS.get(), EN_CPU.get(),
                NS_APLICAR.get() / 1_000_000L, NS_ORACULO.get() / 1_000_000L,
                MenasGpu.resumenDespacho());
    }
}
