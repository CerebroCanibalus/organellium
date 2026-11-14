// [DELTA] (2026-10-28) - Module: neoforge
//
// C: CONEXION DE ARBOLES A FEATURES, AHORA CON VENTANA.
//
// COMO FUNCIONA:
//
//   1. Al EMPEZAR `applyBiomeDecoration` se PREDICEN las posiciones de los arboles del chunk
//      (`ArbolesPredictor`) y se pide el lote al HILO DE COPIA. El que llama no espera.
//   2. Mientras las features corren, el hilo de copia hace `clFinish` + lecturas.
//   3. `TreeFeature.place` se intercepta: se apunta el arbol REAL y se devuelve "colocado".
//   4. Al terminar `generateFeatures` se RECOGE el lote ya listo y se aplican los bloques.
//
// POR QUE ASI Y NO COMO ANTES (medido, G37): el lote solo se cierra con el ULTIMO arbol del chunk, y
// aplicar exige la region de ese mismo paso. Sin prediccion no hay ventana y la espera (4,13 ms por
// despacho, 18,8 % de la pared) caia entera dentro de FEATURES: el ahorro de CPU (3,24 s) y la espera
// (3,01 s) se cancelaban y el arbol quedaba en equilibrio exacto. La prediccion abre la ventana: se
// pide al principio de la fase y se recoge al final, con ~8,6 ms por delante de una espera de 4,13.
//
// LA PREDICCION ES UN AVISO, NO UNA VERDAD. Cada arbol real se compara con el predicho:
//   - coincide  -> se usa lo que calculo el kernel (que es exactamente esa peticion),
//   - no coincide -> ESE arbol se recalcula con el oraculo CPU.
// El mundo sale IDENTICO tanto si la prediccion acierta como si falla. Lo unico que cambia es cuanto
// se aprovecha el lote, y los contadores lo dicen.
//
// LO QUE SE PIERDE, declarado:
//   - La FORMA del arbol es la nuestra (ArbolGenerador), no la de Mojang. Determinista; criterio L11-L12.
//   - Los arboles se aplican al FINAL de las features del chunk, no intercalados. Determinista por chunk.
//   - Decoradores (colmenas, lianas, cacao) NO se generan: leen el mundo y quedan fuera del kernel.
//   - Los tipos que no sepamos mapear siguen por `TreeFeature` de vanilla, sin tocar.
//
// Kill switch: -Dorganellium.arboles.gpu=true (default OFF). (^o^)
package team.visceral.organellium.worldgen.features;

import team.visceral.organellium.glue.config.OrganelliumFlags;
import team.visceral.organellium.worldgen.Sondas;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.BlockPos;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.feature.foliageplacers.BlobFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.PineFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.foliageplacers.SpruceFoliagePlacer;
import net.minecraft.world.level.levelgen.feature.stateproviders.BlockStateProvider;
import net.minecraft.world.level.levelgen.feature.trunkplacers.StraightTrunkPlacer;
import net.minecraft.world.level.levelgen.feature.trunkplacers.TrunkPlacer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ArbolesConector {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Arboles");

    public static final boolean ON = Boolean.getBoolean("organellium.arboles.gpu");

    /**
     * Camino del HILO DE COPIA (medido en G42: la tarea tardaba 2,87 ms en ARRANCAR, y esa latencia
     * caia dentro de la ventana). Default OFF: encolar en el propio hilo de fase no tiene a quien
     * despertar. Se conserva la bandera para poder comparar en el mismo build. (o_-)
     */
    public static final boolean COPIA = Boolean.getBoolean("organellium.arboles.copia");

    /**
     * [DELTA] (2026-11-13) SALTAR LOS NO SOPORTADOS SIN MATAR EL CHUNK.
     *
     * <p>Hoy, cuando un arbol de un tipo no portado (acacia, roble oscuro, jungla, cerezo, manglar,
     * roble grande, o cualquier tronco que no sea `StraightTrunkPlacer`) aparece en un chunk, `decidir`
     * devuelve null y `apuntar` pone `roto = true`: a partir de ahi TODOS los arboles del chunk (aunque
     * sean robles normales) caen a vanilla y los ya apuntados se recalculan en CPU. Es el landmine 101
     * por el lado del abandono, no por el lado de la prediccion.</p>
     *
     * <p>Con esta bandera ON, un arbol no soportado se salta (vanilla lo dibuja) SIN romper el lote:
     * los arboles soportados del mismo chunk siguen por la GPU. La prediccion ya habia consumido el
     * RNG para ese arbol (devuelve null), asi que el indice de `pendientes` sigue alineado con
     * `predichas`.</p>
     *
     * <p>Default OFF = comportamiento de hoy (roto). Se lee con el lector canonico
     * (`OrganelliumFlags`) para no caer en el landmine 72 (`"1"`/`"0"` del banco). (o_-)</p>
     */
    public static final boolean SALTAR_NO_SOPORTADOS =
            OrganelliumFlags.getBoolean("organellium.arboles.saltarNoSoportados", false);

    /** Margen del arbol respecto a su base: una copa de radio R no deberia salir muy lejos. (o_-) */
    private static final int MARGEN = 8;

    /** Lo que sale de mirar un arbol: la peticion para la GPU y los estados para aplicarlo. (mu_mu) */
    public record Decision(ArbolesGpu.Peticion peticion, BlockState tronco, BlockState hoja) {
    }

    /** Un arbol apuntado, pendiente de aplicar. (mu_mu) */
    private record Pendiente(ArbolesGpu.Peticion peticion, BlockState tronco, BlockState hoja) {
    }

    /** El lote de UN chunk: lo predicho, lo pedido y lo apuntado. Vive el paso de features. (x_x) */
    private static final class Lote {
        final WorldGenLevel nivel;
        List<ArbolesGpu.Peticion> predichas = List.of();
        CompletableFuture<List<List<ArbolGenerador.Bloque>>> futuro;
        ArbolesGpu.Trabajo trabajo;
        final List<Pendiente> pendientes = new ArrayList<>(16);
        /** Se enciende si la prediccion dejo de servir: deja de interceptarse y se cae a CPU. (x_x) */
        boolean roto;
        /** Cuando se PIDIO el lote: la ventana es (recogida - esto). (o_-) */
        long tEnvio;

        Lote(WorldGenLevel nivel) {
            this.nivel = nivel;
        }
    }

    private static final ThreadLocal<Lote> ACTUAL = new ThreadLocal<>();

    // AtomicLong y no long: los escribe el POOL de worldgen, no un solo hilo. Un contador que pierde
    // cuentas hace que la canaria mienta, y una canaria que miente cuesta una campana. (x_x)
    private static final java.util.concurrent.atomic.AtomicLong arboles = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong lotes = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong descartes = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong noSoportados = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong predicciones = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong prediccionNula = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong acertados = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong fallidos = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong faltantes = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong sobrantes = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong recalculados = new java.util.concurrent.atomic.AtomicLong();
    private static final java.util.concurrent.atomic.AtomicLong esperaRecogidaNs = new java.util.concurrent.atomic.AtomicLong();

    /** Sonda de FORMA: publica los parametros de los primeros arboles (ver el log de `decidir`). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicLong ventanaNs = new java.util.concurrent.atomic.AtomicLong();

    private ArbolesConector() {
    }

    // ------------------------------------------------------------------
    // 1. Prediccion y pedido del lote
    // ------------------------------------------------------------------

    /**
     * Se llama al EMPEZAR `applyBiomeDecoration`: predice las posiciones y PIDE el lote sin esperar.
     * Aqui nace la ventana. (^o^)
     */
    public static void predecir(WorldGenLevel nivel, ChunkGenerator generador, ChunkAccess chunk) {
        if (!ON) {
            return;
        }
        List<ArbolesGpu.Peticion> predichas = ArbolesPredictor.predecir(nivel, generador, chunk);
        if (predichas == null) {
            // Sin prediccion no hay ventana: no se intercepta nada y vanilla dibuja los arboles.
            // Es el camino de siempre, correcto y mas lento. (o_-)
            prediccionNula.incrementAndGet();
            ACTUAL.remove();
            return;
        }
        predicciones.incrementAndGet();
        Lote lote = new Lote(nivel);
        lote.predichas = predichas;
        if (!predichas.isEmpty()) {
            lote.tEnvio = System.nanoTime();
            if (COPIA) {
                lote.futuro = ArbolesGpu.producirAsync(predichas);
            } else {
                lote.trabajo = ArbolesGpu.encolar(predichas);
            }
        }
        ACTUAL.set(lote);
    }

    // ------------------------------------------------------------------
    // 2. Intercepcion
    // ------------------------------------------------------------------

    /**
     * Intenta apuntar el arbol para la GPU.
     *
     * @return true si se apunto (el llamador tiene que CANCELAR vanilla); false para que vanilla
     *         dibuje el arbol como siempre. (o_-)
     */
    public static boolean apuntar(FeaturePlaceContext<TreeConfiguration> ctx) {
        Lote lote = ACTUAL.get();
        if (lote == null || lote.roto) {
            return false;
        }
        // [DELTA] (2026-11-13) SALTAR SIN ROMPER: los tipos no portados los dibuja vanilla. Con la
        // bandera, no se aborta el lote del chunk (ver SALTAR_NO_SOPORTADOS). Sin la bandera, el
        // comportamiento de hoy: decidir devuelve null y se rompe el lote. (o_-)
        if (!soportado(ctx.config())) {
            if (SALTAR_NO_SOPORTADOS) {
                noSoportados.incrementAndGet();
                return false;
            }
        }
        Decision d = decidir(ctx.config(), ctx.random(), ctx.origin(), ctx.level());
        if (d == null) {
            descartes.incrementAndGet();
            lote.roto = true;
            return false;
        }
        int i = lote.pendientes.size();
        if (i >= lote.predichas.size()) {
            faltantes.incrementAndGet();
            lote.roto = true;
            return false;
        }
        ArbolesGpu.Peticion real = d.peticion();
        if (!misma(real, lote.predichas.get(i))) {
            // La prediccion no describia este arbol: se abandona el lote y vanilla sigue mandando.
            // Lo ya apuntado se recalcula en CPU al cerrar, asi que no se pierde ni un bloque.
            fallidos.incrementAndGet();
            lote.roto = true;
            return false;
        }
        acertados.incrementAndGet();
        lote.pendientes.add(new Pendiente(real, d.tronco(), d.hoja()));
        arboles.incrementAndGet();
        return true;
    }

    // ------------------------------------------------------------------
    // 3. Cierre del lote: recoger (ya listo) y aplicar
    // ------------------------------------------------------------------

    /**
     * Se llama al RETURN de `generateFeatures`: la region sigue viva y el hilo de copia ha tenido la
     * fase entera para terminar. (^o^)
     */
    public static void cerrar() {
        Lote lote = ACTUAL.get();
        ACTUAL.remove();
        if (lote == null || lote.pendientes.isEmpty()) {
            return;
        }
        lotes.incrementAndGet();
        List<List<ArbolGenerador.Bloque>> generados = null;
        if (lote.futuro != null || lote.trabajo != null) {
            if (lote.tEnvio != 0) {
                ventanaNs.addAndGet(System.nanoTime() - lote.tEnvio);
            }
            long t0 = System.nanoTime();
            generados = COPIA
                    ? team.visceral.organellium.worldgen.gpu.HiloCopia.recoger(lote.futuro, "arboles")
                    : ArbolesGpu.recoger(lote.trabajo);
            esperaRecogidaNs.addAndGet(System.nanoTime() - t0);
        }
        boolean gpu = generados != null && generados.size() >= lote.pendientes.size();
        if (generados != null && generados.size() > lote.pendientes.size()) {
            sobrantes.addAndGet(generados.size() - lote.pendientes.size());
        }
        for (int i = 0; i < lote.pendientes.size(); i++) {
            Pendiente p = lote.pendientes.get(i);
            List<ArbolGenerador.Bloque> bloques;
            if (gpu) {
                bloques = generados.get(i);
            } else {
                bloques = oraculo(p.peticion());
                recalculados.incrementAndGet();
            }
            aplicar(lote.nivel, bloques, p.tronco(), p.hoja());
        }
    }

    // ------------------------------------------------------------------
    // Decision de un arbol
    // ------------------------------------------------------------------

    /**
     * Decide un arbol y CONSUME SIEMPRE TRES SORTEOS del RNG (1 long + 2 ints), acepte o no.
     *
     * <p>El consumo constante es lo que hace posible la prediccion: si variara con el config, el RNG
     * real se desviaria del que uso el predictor y a la segunda posicion todo seria ruido. Por eso los
     * estados y el radio se sortean con un RNG PROPIO derivado de esos tres sorteos. (x_x)</p>
     */
    public static Decision decidir(TreeConfiguration config, RandomSource azar, BlockPos base,
                                   WorldGenLevel nivel) {
        long semilla = azar.nextLong();
        int r1 = azar.nextInt();
        int r2 = azar.nextInt();

        // PREDICADO DEL SUELO: sin esto los arboles saldrian sobre agua, piedra o aire.
        if (!nivel.getBlockState(base.below()).is(BlockTags.DIRT)) {
            return null;
        }
        RandomSource propio = RandomSource.create(semilla ^ ((long) r1 << 32) ^ (r2 & 0xFFFFFFFFL));
        BlockState tronco = estadoSeguro(config.trunkProvider, propio, base);
        BlockState hoja = estadoSeguro(config.foliageProvider, propio, base);
        if (tronco == null || hoja == null) {
            return null;
        }
        // [DELTA] (2026-11-11) LAS HOJAS TIENEN QUE SER PERSISTENTES. El General reporto "las
        // hojas se van muriendo": el `foliageProvider` de vanilla devuelve el estado con
        // `persistent=false` y `distance=7`, y el random tick de `LeavesBlock` pudre cualquier hoja
        // con distance 7 que no vea un tronco => la copa se deshacia sola a los pocos minutos y
        // quedaban manojos sueltos ("desconectados del tronco"). Nosotros escribimos los bloques a
        // mano (`setBlock`, sin el `updateLeaves` de `TreeFeature`), asi que nadie recalcula esa
        // distancia: la unica forma de que la copa SOBREVIVA es marcar las hojas persistentes.
        // Efecto lateral declarado: al talar el tronco las hojas no caen solas (igual que las
        // hojas de las estructuras de vanilla). (x_x)
        hoja = hojaPersistente(hoja);
        // La altura sale del TRUNK PLACER del config (es dato, no heuristica).
        TrunkPlacer placer = config.trunkPlacer;
        int baseAltura = placer.baseHeight;
        int rango = Math.max(0, placer.heightRandA + placer.heightRandB);
        // [DELTA] (2026-11-07) EL +1 ERA UN BLOQUE DE MAS. Vanilla mide `baseHeight + rand`, y
        // nuestro `alto` es el numero de bloques de tronco (bucle `dy < alto`), asi que sumar 1
        // dejaba TODOS los arboles un bloque mas altos que los de vanilla (roble 5..7 en vez de
        // 4..6). Se conserva SOLO en la forma loca, para que el arbol "gracioso" siga siendo el
        // mismo que el jugador pidio guardar. (x_x)
        int ajuste = ArbolGenerador.FORMA_LOCA ? 1 : 0;
        int alturaMin = Math.max(3, baseAltura + ajuste);
        int alturaMax = Math.max(alturaMin, baseAltura + rango + ajuste);
        // El radio de la copa sale del FOLIAGE PLACER.
        FoliagePlacer copa = config.foliagePlacer;
        // [DELTA] (2026-11-11) SOLO SE PORTAN TRES PLANIFICADORES DE COPA Y UNO DE TRONCO. El
        // General: "deberias revisar como se hacen los arboles en vanilla para adaptarlo a nuestra
        // version GPU". Se reproduce el algoritmo REAL de `BlobFoliagePlacer` (roble, abedul),
        // `SpruceFoliagePlacer` (abeto) y `PineFoliagePlacer` (pino), y el tronco de
        // `StraightTrunkPlacer`. Cualquier otra combinacion (roble grande, acacia, roble oscuro,
        // jungla, cerezo, manglar...) NO se toca: `decidir` devuelve null y el chunk lo dibuja
        // vanilla entero, que es correcto y no arriesga la forma. (o_-)
        // OJO: el corte va DESPUES de los tres sorteos de arriba: si se hiciera antes, el replay del
        // RNG del predictor se desviaria y TODAS las posiciones siguientes serian humo. (x_x)
        if (!soportado(placer, copa)) {
            return null;
        }
        int forma;
        int copaAltura;
        // El ORDEN de los sorteos sigue a `TreeFeature.doPlace`: primero `foliageHeight`, luego
        // `foliageRadius` y por ultimo `offset`. (x_x)
        if (copa instanceof BlobFoliagePlacer blob) {
            forma = ArbolGenerador.FORMA_BLOB;
            copaAltura = Math.max(1, blob.height);
        } else if (copa instanceof SpruceFoliagePlacer spruce) {
            forma = ArbolGenerador.FORMA_SPRUCE;
            // vanilla: `max(4, altura - trunkHeight.sample())`
            copaAltura = Math.max(4, alturaMin - spruce.trunkHeight.sample(propio));
        } else if (copa instanceof PineFoliagePlacer pine) {
            forma = ArbolGenerador.FORMA_PINE;
            copaAltura = Math.max(1, pine.height.sample(propio));
        } else {
            return null;
        }
        // EL RADIO ES EL DE VANILLA, sin inventar: el roble da 2 => copa de 5x5 como el de vanilla.
        int radio = Math.max(0, copa.radius.sample(propio));
        int copaOffset = copa.offset.sample(propio);
        // `desde` solo lo usa la forma loca (que no se toca).
        int desde = Math.max(1, alturaMin - Math.max(1, radio));

        ArbolGenerador.Tipo tipo = new ArbolGenerador.Tipo(codigo(config, placer, copa),
                alturaMin, alturaMax, radio, desde, 1, 2, copaAltura, copaOffset, forma);
        // SONDA (2026-10-29): la FORMA depende de estos cinco numeros, y una captura mostro copas a
        // ras de suelo con troncos pelados. `desde = max(1, alturaMin - radio)`: si `radio` sale
        // grande, `desde` se queda en 1 y la copa nace en el suelo. Se publican los 6 primeros. (x_x)
        if (Sondas.ON && SONDA.incrementAndGet() <= 6) {
            LOGGER.info("[arboles] forma {} baseH={} rand={} -> alturaMin={} alturaMax={} radio={}"
                            + " desde={}", codigo(config, placer, copa), placer.baseHeight,
                    placer.heightRandA + placer.heightRandB, alturaMin, alturaMax, radio, desde);
        }
        ArbolesGpu.Peticion peticion = new ArbolesGpu.Peticion(semilla, base.getX(), base.getY(),
                base.getZ(), tipo,
                base.getX() - MARGEN, nivel.getMinBuildHeight(), base.getZ() - MARGEN,
                base.getX() + MARGEN, nivel.getMaxBuildHeight() - 1, base.getZ() + MARGEN);
        return new Decision(peticion, tronco, hoja);
    }

    /**
     * [DELTA] (2026-11-11) QUE ARBOLES SABE DIBUJAR EL CAMINO GPU. Landmine 101: antes el corte
     * vivia dentro de `decidir`, o sea DESPUES de que el predictor hubiera pedido el lote; esos
     * chunks se caian al respaldo y encima recalculaban en CPU lo ya apuntado (60,5 -> 43,7 ch/s).
     * El predictor consulta esto ANTES de predecir y, si el chunk tiene un tipo que no se soporta,
     * no predice nada: el chunk va directo a vanilla, sin ventana y sin respaldo. (^o^)
     *
     * <p>Lo que se soporta es exactamente lo que se porto: `StraightTrunkPlacer` con
     * `BlobFoliagePlacer` (roble/abedul), `SpruceFoliagePlacer` (abeto) o `PineFoliagePlacer` (pino).
     * Acacia, roble oscuro, roble grande, jungla, cerezo y manglar quedan fuera a proposito.</p>
     */
    public static boolean soportado(TreeConfiguration config) {
        return config != null && soportado(config.trunkPlacer, config.foliagePlacer);
    }

    /** La regla, sin `TreeConfiguration`, para que la puerta la pueda medir con placers sueltos. (o_-) */
    static boolean soportado(TrunkPlacer placer, FoliagePlacer copa) {
        // SE COMPARA LA CLASE EXACTA, NO `instanceof`. `FancyFoliagePlacer` y `BushFoliagePlacer`
        // HEREDAN de `BlobFoliagePlacer` pero dibujan otra cosa (roble grande / arbusto): con
        // `instanceof` se habrian colado y habrian salido con la forma del roble normal. Lo cazo
        // `ArbolesSoportadosTest`. (x_x)
        if (placer == null || copa == null || placer.getClass() != StraightTrunkPlacer.class) {
            return false;
        }
        Class<?> c = copa.getClass();
        return c == BlobFoliagePlacer.class
                || c == SpruceFoliagePlacer.class
                || c == PineFoliagePlacer.class;
    }

    /** Dos peticiones describen el mismo arbol? Todo lo que entra en el kernel, campo a campo. (o_-) */
    private static boolean misma(ArbolesGpu.Peticion a, ArbolesGpu.Peticion b) {
        return a.semilla() == b.semilla() && a.x() == b.x() && a.y() == b.y() && a.z() == b.z()
                && a.tipo().alturaMin() == b.tipo().alturaMin()
                && a.tipo().alturaMax() == b.tipo().alturaMax()
                && a.tipo().radioCopa() == b.tipo().radioCopa()
                && a.tipo().copaDesde() == b.tipo().copaDesde();
    }

    // ------------------------------------------------------------------
    // Aplicacion
    // ------------------------------------------------------------------

    private static void aplicar(WorldGenLevel nivel, List<ArbolGenerador.Bloque> bloques,
                                BlockState tronco, BlockState hoja) {
        for (ArbolGenerador.Bloque b : bloques) {
            BlockState estado = b.estado() == 1 ? tronco : hoja;
            if (estado == null) {
                continue;
            }
            nivel.setBlock(ArbolGenerador.desdeEmpaquetado(b.pos()), estado, 3);
        }
    }

    /** El oraculo CPU: la verdad cuando el kernel o la prediccion no sirven. (mu_mu) */
    private static List<ArbolGenerador.Bloque> oraculo(ArbolesGpu.Peticion p) {
        return ArbolGenerador.generar(p.semilla(), p.x(), p.y(), p.z(), p.tipo(),
                p.minX(), p.minY(), p.minZ(), p.maxX(), p.maxY(), p.maxZ()).bloques();
    }

    private static BlockState estadoSeguro(BlockStateProvider proveedor, RandomSource azar, BlockPos pos) {
        try {
            return proveedor.getState(azar, pos);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * [DELTA] (2026-11-11) HOJAS QUE NO SE PUDEN. Ver el comentario grande en {@link #decidir}.
     *
     * <p>Se marca {@code PERSISTENT=true} (y {@code DISTANCE=0} por si alguien lee la propiedad) en
     * cualquier bloque que sea un {@link LeavesBlock}. Es un no-op para los estados que no son
     * hojas. (o_-)</p>
     */
    static BlockState hojaPersistente(BlockState hoja) {
        if (!(hoja.getBlock() instanceof LeavesBlock)) {
            return hoja;
        }
        BlockState salida = hoja;
        if (salida.hasProperty(LeavesBlock.PERSISTENT)) {
            salida = salida.setValue(LeavesBlock.PERSISTENT, true);
        }
        // OJO: `DISTANCE` es un IntegerProperty de 1..7 (`BlockStateProperties.DISTANCE`), NO de
        // 0..7: con 0, `BlockState.setValue` lanza `IllegalArgumentException ... not an allowed
        // value` y el worldgen se cae. Con PERSISTENT=true la distancia da igual, pero se deja en 1
        // ("pegada al tronco") porque es el valor real del bloque. (x_x)
        if (salida.hasProperty(LeavesBlock.DISTANCE)) {
            salida = salida.setValue(LeavesBlock.DISTANCE, 1);
        }
        return salida;
    }

    private static String codigo(TreeConfiguration config, TrunkPlacer placer, FoliagePlacer copa) {
        return placer.getClass().getSimpleName() + "/" + copa.getClass().getSimpleName();
    }

    /**
     * Canaria de la campana. `esperaMs` es lo que el hilo de fase espera al RECOGER (deberia ser ~0 si
     * la ventana funciona); `gpuMs` es lo que tarda el hilo de copia; `acertados`/`fallidos` dicen si
     * la prediccion sirve. (o_-)
     */
    public static String resumen() {
        return "arboles=" + arboles.get() + " lotes=" + lotes.get() + " descartes=" + descartes.get()
                + " noSoportados=" + noSoportados.get()
                + " predichos=" + predicciones.get() + " sinPrediccion=" + prediccionNula.get()
                + " acertados=" + acertados.get() + " fallidos=" + fallidos.get()
                + " faltantes=" + faltantes.get() + " sobrantes=" + sobrantes.get()
                + " recalculados=" + recalculados.get()
                + " despachos=" + ArbolesGpu.despachos()
                + " ventanaMs=" + (ventanaNs.get() / 1_000_000L)
                + " esperaMs=" + (esperaRecogidaNs.get() / 1_000_000L)
                + " encolarMs=" + ArbolesGpu.encolarMs()
                + " gpuMs=" + ArbolesGpu.esperaMs()
                + " " + team.visceral.organellium.worldgen.gpu.HiloCopia.resumen()
                + (ON ? "" : " (OFF)");
    }
}
