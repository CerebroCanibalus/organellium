// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * [DELTA] C5: LA ESCRITURA (el coral): el <b>cuadro</b> de una celda (la paleta + un indice por
 * bloque) y su volcado a las secciones del chunk.
 *
 * <p>LA CADENA COMPLETA (quien produce que):
 * <ol>
 *   <li>la <b>monda</b> dice roca o aire (un bit por bloque);</li>
 *   <li>el <b>riñon</b> dice agua, lava o nada;</li>
 *   <li>las <b>reglas de superficie</b> reemplazan la piel (hierba, tierra, grava...);</li>
 *   <li>la <b>escritura</b> junta los tres en un id de paleta y lo vuelca.</li>
 * </ol>
 *
 * <p><b>POR QUE UN ID Y UNA PALETA</b>: un chunk son 98.304 bloques y casi todos son 3 o 4
 * estados distintos =&gt; un byte por bloque con la lista aparte (la "paleta") es 12 veces menos
 * memoria que un array de referencias, y el volcado es un recorrido contiguo (el orden de la
 * paleta lo decide quien produce). <b>SIN `level.setBlockState` POR BLOQUE</b>: el volcado entra
 * por la SECCION ({@code LevelChunkSection.setBlockState}), que no toca luz, ni vecinos, ni
 * altura: es el mismo camino que usa el fill de vanilla.
 *
 * <p>LO QUE LA SECCION NO HACE: marcar el agua para el post-proceso (vanilla lo hace en su
 * {@code BlockColumn}) =&gt; el volcado DEVUELVE las posiciones con fluido para que el llamador
 * las marque (una lista corta, no un recorrido extra por bloque).
 */
public final class OrganelliumCoralEscritura {

    /** [DELTA] La paleta del cuadro: los estados (por id) y su inversa. */
    public static final class Paleta {
        private final List<BlockState> estados = new ArrayList<>();
        private final Map<BlockState, Integer> ids = new LinkedHashMap<>();

        public Paleta() {
        }

        /** [DELTA] El id de un estado (se anade si es nuevo). */
        public int id(BlockState estado) {
            Integer id = this.ids.get(estado);
            if (id != null) {
                return id;
            }
            int nuevo = this.estados.size();
            if (nuevo > 255) {
                throw new IllegalStateException("la paleta de la celda pasa de 256 estados: el "
                        + "cuadro es de un byte por bloque (o_O)");
            }
            this.estados.add(estado);
            this.ids.put(estado, nuevo);
            return nuevo;
        }

        /** [DELTA] El id de un estado SIN anadirlo (-1 si no esta). */
        public int buscar(BlockState estado) {
            Integer id = this.ids.get(estado);
            return id == null ? -1 : id;
        }

        public BlockState estado(int id) {
            return this.estados.get(id & 0xFF);
        }

        public int tamano() {
            return this.estados.size();
        }

        public List<BlockState> estados() {
            return List.copyOf(this.estados);
        }

        /** [DELTA] La inversa (para el compilador de reglas: estado =&gt; id). */
        public Map<BlockState, Integer> idPorEstado() {
            return Map.copyOf(this.ids);
        }
    }

    /**
     * [DELTA] El cuadro de una celda: la geometria, la paleta y un id por bloque (orden
     * {@code x + blocksX * (y + blocksY * z)}, el MISMO que el resto del coral).
     *
     * <p><b>{@code ids} PUEDE SER {@code null}</b> cuando el pipeline residente ha empaquetado la
     * celda: entonces los bloques viven en {@link #secciones()} (ya en el formato de
     * {@code SimpleBitStorage}) y no hace falta que ningun id cruce a la CPU.
     */
    public record Cuadro(int startX, int startY, int startZ,
                         int blocksX, int blocksY, int blocksZ,
                         Paleta paleta, byte[] ids, Empaquetado secciones) {

        /** [DELTA] Compatibilidad con el camino por bloque (tests y puertas de paridad). */
        public Cuadro(int startX, int startY, int startZ, int blocksX, int blocksY, int blocksZ,
                      Paleta paleta, byte[] ids) {
            this(startX, startY, startZ, blocksX, blocksY, blocksZ, paleta, ids, null);
        }

        public int indice(int x, int y, int z) {
            return x + this.blocksX * (y + this.blocksY * z);
        }

        public BlockState en(int x, int y, int z) {
            if (this.ids == null) {
                throw new IllegalStateException("el cuadro vino EMPAQUETADO (`organellium.coral."
                        + "gpu.residente`): no hay ids por bloque (o_O)");
            }
            return this.paleta.estado(this.ids[indice(x, y, z)]);
        }
    }

    /**
     * [DELTA] (2026-10-23) LA CELDA EMPAQUETADA: una seccion por entrada, en el formato EXACTO de
     * {@link net.minecraft.util.SimpleBitStorage} mas las cuentas de vanilla.
     *
     * <p>EL ORDEN DE LAS SECCIONES: {@code ((cz * secX + cx) * secY + sy)}, con {@code cx/cz} los
     * 0..3 del chunk dentro de la celda y {@code sy} la seccion vertical (0 = la de abajo).
     *
     * <p>LAS CUENTAS: {@code noAire/ticking/tickingFluido} son las que vanilla recalcula con
     * {@code recalcBlockCounts()} (4.096 {@code get} por seccion = 1,57 M por celda). La GPU las
     * cuenta con las tablas de la paleta, asi que el resultado es <b>el mismo numero</b> sin
     * recorrer la seccion.
     */
    public record Empaquetado(int secX, int secY, int secZ, int bits, int longsPorSeccion,
                              long[][] longs, int[] uniforme, int[] noAire, int[] ticking,
                              int[] tickingFluido, int[] fluidoCuenta) {

        /** [DELTA] La seccion del chunk (cx,cz dentro de la celda) y la franja vertical sy. */
        public int seccion(int cx, int cz, int sy) {
            return ((cz * this.secX + cx) * this.secY + sy);
        }

        /**
         * [DELTA] MEMORIA (2026-12-14): los longs del CHUNK de la seccion `sec`. La celda se guarda
         * partida por chunk (`longs[cz*secX+cx]`) para poder soltar cada trozo al servirse. (o_-)
         */
        public long[] longsDeSeccion(int sec) {
            long[] c = this.longs[sec / this.secY];
            if (c == null) {
                throw new IllegalStateException("la seccion " + sec + " ya se sirvio: sus longs se"
                        + " soltaron. Si esto salta, un chunk se volco DOS veces para la misma"
                        + " celda (invariante: 16 servicios por celda) (o_O)");
            }
            return c;
        }

        /** [DELTA] Longs de la celda entera (para la sonda; no fuerza ningun chunk vivo). (μ_μ) */
        public int longsTotales() {
            return this.secX * this.secY * this.secZ * this.longsPorSeccion;
        }

        /** [DELTA] Suelta el chunk (cx,cz) ya servido: deja de retenerse su 1/16 de la celda. (^-^) */
        public void soltar(int cx, int cz) {
            this.longs[cz * this.secX + cx] = null;
        }
    }

    private OrganelliumCoralEscritura() {
    }

    /**
     * [DELTA] La COMPOSICION de la base: la monda (roca/aire) y el riñon (agua/lava) =&gt; un id
     * de paleta por bloque. Es el paso que convierte los dos mapas en bloques.
     *
     * @param idAire el id de la paleta del aire (0 casi siempre)
     */
    public static byte[] componer(byte[] roca, byte[] fluido, int idAire, int idRoca,
                                  int idAgua, int idLava) {
        if (roca.length != fluido.length) {
            throw new IllegalArgumentException("la mascara de roca (" + roca.length + ") y la de "
                    + "fluido (" + fluido.length + ") no miden lo mismo (o_O)");
        }
        byte[] ids = new byte[roca.length];
        for (int i = 0; i < ids.length; i++) {
            if (roca[i] != 0) {
                ids[i] = (byte) idRoca;
            } else {
                byte f = fluido[i];
                ids[i] = (byte) (f == OrganelliumGpuRinon.AGUA ? idAgua
                        : f == OrganelliumGpuRinon.LAVA ? idLava : idAire);
            }
        }
        return ids;
    }

    /**
     * [DELTA] El VOLCADO de una franja de 16 bloques de alto del cuadro a UNA seccion: es el
     * contenedor de estados de la seccion (el "memcpy") + el recuento de bloques de vanilla.
     *
     * @param xBase    el X local del cuadro que corresponde al (0,0) de la seccion
     * @param zBase    el Z local del cuadro que corresponde al (0,0) de la seccion
     * @param ySeccion el Y del MUNDO del primer bloque de la seccion
     * @param fluidos  aqui se apuntan las posiciones con fluido (para el post-proceso de vanilla)
     * @return cuantos bloques se escribieron ({@code 0} =&gt; la franja no toca esa seccion)
     */
    /** [DELTA] Gate del salteo aire-sobre-aire (`organellium.coral.volcar.skipAir`). */
    private static final boolean SKIP_AIRE =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.volcar.skipAir", "true"));

    /** [DELTA] (2026-10-26) Sonda del TOPE en la escritura (gate: `organellium.gpu.profiling`). */
    private static final boolean SONDA_TOPE = Boolean.getBoolean("organellium.gpu.profiling");
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_TOPE_N =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Kill-switch del camino empaquetado (default ON). */
    private static final boolean EMPAQUETADO =
            !"false".equalsIgnoreCase(
                    System.getProperty("organellium.coral.volcar.empaquetado", "true"));
    /**
     * [DELTA] Gate del camino de seccion uniforme (`organellium.coral.volcar.uniformes`).
     *
     * <p><b>APAGADO POR DEFECTO (2026-10-23, medido en LIVE)</b>: gano +7,0 % en pregen pero
     * destrozo el gameplay — MSPT p99 48 -> 301 ms (+523 %). La causa es MEMORIA, no CPU: el Data
     * con 8 bits reserva 4.096 B por seccion donde vanilla usa 0 para una uniforme (24 secciones
     * x 4 KB = 98 KB por chunk extra) => presion de GC, y cada pausa cae dentro de un tick.
     * El arreglo correcto es bits MINIMOS (1-4) + un `PaletteResize` que crezca de verdad
     * (reimplementar `PalettedContainer.onResize`, que no esta en el AT). Hasta entonces, OFF.
     */

    private static final boolean UNIFORMES =
            !"false".equalsIgnoreCase(System.getProperty("organellium.coral.volcar.uniformes", "false"));

    /** [DELTA] Sonda: secciones UNIFORMES instaladas de una vez. */
    public static final java.util.concurrent.atomic.AtomicLong SECCIONES_UNIFORMES =
            new java.util.concurrent.atomic.AtomicLong();

    /** [DELTA] @return el estado si los 4.096 bloques de la seccion son el MISMO, o null. */
    private static BlockState estadoUniforme(Cuadro cuadro, int xBase, int ySeccion, int zBase) {
        BlockState primero = null;
        for (int y = 0; y < 16; y++) {
            int localY = ySeccion + y - cuadro.startY();
            if (localY < 0 || localY >= cuadro.blocksY()) {
                return null; // fuera del cuadro: no es uniforme trivial
            }
            for (int z = 0; z < 16; z++) {
                int localZ = zBase + z;
                if (localZ < 0 || localZ >= cuadro.blocksZ()) {
                    return null;
                }
                for (int x = 0; x < 16; x++) {
                    int localX = xBase + x;
                    if (localX < 0 || localX >= cuadro.blocksX()) {
                        return null;
                    }
                    BlockState e = cuadro.en(localX, localY, localZ);
                    if (primero == null) {
                        primero = e;
                    } else if (e != primero) {
                        return null;
                    }
                }
            }
        }
        return primero;
    }

    /**
     * [DELTA] Instala la seccion ENTERA en una asignacion: `Data(Configuration, ZeroBitStorage,
     * SingleValuePalette)`. Usa los AT de `PalettedContainer$Data`, su constructor, `$Configuration`
     * y `SingleValuePalette <init>` (ya presentes en accesstransformer.cfg desde W3.10).
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void instalarUniforme(LevelChunkSection seccion, BlockState estado) {
        // [DELTA] (2026-10-23) LA FORMA BARATA DE VANILLA, y la unica CORRECTA: 0 bits +
        // paleta de UNA entrada. `ZeroBitStorage` es inmutable, pero el primer `set` con otro
        // bloque pasa por `HashMapPalette.idFor` -> `resizeHandler.onResize` (el CONTENEDOR, no
        // un no-op) -> el contenedor reconstruye el Data. El `(id, st) -> id` de antes era el bug.
        PalettedContainer<BlockState> contenedor = seccion.states;
        PalettedContainer.Configuration<BlockState> conf = new PalettedContainer.Configuration<>(
                PalettedContainer.Strategy.SINGLE_VALUE_PALETTE_FACTORY, 0);
        net.minecraft.world.level.chunk.Palette<BlockState> paleta = conf.factory()
                .create(0, REGISTRO, contenedor, List.of(estado));
        contenedor.data = new PalettedContainer.Data<>(conf,
                new net.minecraft.util.ZeroBitStorage(4096), paleta);
        seccion.recalcBlockCounts();
    }

    /** [DELTA] Sonda: secciones salteadas (aire sobre aire) y ms acumulados de volcar. */
    public static final java.util.concurrent.atomic.AtomicLong SECCIONES_AIRE =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong MS_VOLCAR =
            new java.util.concurrent.atomic.AtomicLong();
    public static final java.util.concurrent.atomic.AtomicLong BLOQUES_ESCRITOS =
            new java.util.concurrent.atomic.AtomicLong();

    /** [DELTA] true si TODA la seccion del cuadro es aire (recorrido barato: sin `set`). */
    private static boolean soloAire(Cuadro cuadro, int xBase, int ySeccion, int zBase) {
        for (int y = 0; y < 16; y++) {
            int localY = ySeccion + y - cuadro.startY();
            if (localY < 0 || localY >= cuadro.blocksY()) {
                continue;
            }
            for (int z = 0; z < 16; z++) {
                int localZ = zBase + z;
                if (localZ < 0 || localZ >= cuadro.blocksZ()) {
                    continue;
                }
                for (int x = 0; x < 16; x++) {
                    int localX = xBase + x;
                    if (localX < 0 || localX >= cuadro.blocksX()) {
                        continue;
                    }
                    if (!cuadro.en(localX, localY, localZ).isAir()) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    public static int enSeccion(Cuadro cuadro, LevelChunkSection seccion,
                                int xBase, int ySeccion, int zBase, List<BlockPos> fluidos) {
        // [DELTA] (2026-10-23) AIRE SOBRE AIRE NO SE ESCRIBE.
        // POR QUE (el coste de volcar): una celda escribe 1,57 M bloques con `set` + un
        // `getFluidState()` por bloque. Pero en una columna de 384, TODO lo que esta por encima
        // de la superficie es aire: en un chunk tipico son ~19 de 24 secciones (79%) que hoy se
        // recorren y se "escriben" con aire sobre aire. Si el destino ya esta vacio
        // (`hasOnlyAir`) y el cuadro tambien, no hay nada que hacer: mismo mundo, cero trabajo.
        // Es el unico abaratamiento que no tiene techo de vanilla. (⌒‿⌒)
        if (SKIP_AIRE && seccion.hasOnlyAir() && soloAire(cuadro, xBase, ySeccion, zBase)) {
            SECCIONES_AIRE.incrementAndGet();
            return 0;
        }
        // [DELTA] (2026-10-23) SECCION UNIFORME => SE INSTALA ENTERA, SIN UN `set`.
        // POR QUE (medido): `volcar` son 3,6 s de CPU por pregen y el 79% de las secciones del
        // mundo son UNIFORMES (piedra, deepslate, aire, agua). Escribirlas con `set` por bloque
        // cuesta 4.096 x (acquire + palette.idFor + storage.set). Con el AT que YA existe
        // (`PalettedContainer.data`, `$Data`, `$Data <init>`, `SingleValuePalette <init>`,
        // `ZeroBitStorage`) se construye el Data y se ASIGNA: una asignacion por seccion.
        // 4.096 operaciones con lock -> 3 allocaciones + 1 asignacion. (＾▽＾)
        if (UNIFORMES) {
            BlockState unico = estadoUniforme(cuadro, xBase, ySeccion, zBase);
            if (unico != null) {
                instalarUniforme(seccion, unico);
                SECCIONES_UNIFORMES.incrementAndGet();
                if (fluidos != null && !unico.isAir() && !unico.getFluidState().isEmpty()) {
                    for (int y = 0; y < 16; y++) {
                        int mundoY = ySeccion + y;
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                fluidos.add(new BlockPos(cuadro.startX() + xBase + x, mundoY,
                                        cuadro.startZ() + zBase + z));
                            }
                        }
                    }
                }
                return 4096;
            }
        }
        int escritos = enContenedor(cuadro, seccion.states, xBase, ySeccion, zBase, fluidos);
        if (escritos > 0) {
            // El contenedor es el memcpy; los recuentos (hasOnlyAir/ticking) son de la seccion y
            // vanilla los usa para las decisiones de luz y de render => se recalculan UNA vez.
            seccion.recalcBlockCounts();
        }
        return escritos;
    }

    /**
     * [DELTA] El volcado a un CONTENEDOR de estados (una seccion): un {@code set} por bloque, sin
     * mundo, sin luz, sin vecinos. Es la parte que se paga 4.096 veces por seccion.
     */
    public static int enContenedor(Cuadro cuadro, PalettedContainer<BlockState> contenedor,
                                   int xBase, int ySeccion, int zBase,
                                   List<BlockPos> fluidos) {
        int escritos = 0;
        for (int y = 0; y < 16; y++) {
            int mundoY = ySeccion + y;
            int localY = mundoY - cuadro.startY();
            if (localY < 0 || localY >= cuadro.blocksY()) {
                continue;
            }
            for (int z = 0; z < 16; z++) {
                int localZ = zBase + z;
                if (localZ < 0 || localZ >= cuadro.blocksZ()) {
                    continue;
                }
                for (int x = 0; x < 16; x++) {
                    int localX = xBase + x;
                    if (localX < 0 || localX >= cuadro.blocksX()) {
                        continue;
                    }
                    BlockState estado = cuadro.en(localX, localY, localZ);
                    contenedor.set(x, y, z, estado);
                    escritos++;
                    // [DELTA] (2026-10-23) EL FLUIDO SE PREGUNTA SOLO SI PUEDE HABERLO.
                    // `getFluidState()` era una llamada VIRTUAL por bloque (1,57 M por celda) y el
                    // 79% del volumen es AIRE, que nunca tiene fluido. Con el `isAir()` delante se
                    // quitan esas 1,2 M de llamadas por celda y el resultado es identico.
                    // (El `fill()` de seccion uniforme NO existe en PalettedContainer: su unica
                    // palanca real es el lock de `set()`, que ya tenemos en
                    // PalettedContainerWriteLockMixin, gateado por `organellium.section.lock`.) (^o^)
                    if (fluidos != null && !estado.isAir() && !estado.getFluidState().isEmpty()) {
                        fluidos.add(new BlockPos(cuadro.startX() + localX, mundoY,
                                cuadro.startZ() + localZ));
                    }
                }
            }
        }
        return escritos;
    }

    /**
     * [DELTA] El volcado real: la celda (4x4 chunks) a las secciones del chunk.
     *
     * <p>La celda ES la region del lattice (4x4 chunks alineados a 64) =&gt; el cuadro cubre los
     * 16 chunks enteros y cada chunk recibe su trozo. Las posiciones con fluido se devuelven para
     * que el llamador las marque ({@code chunk.markPosForPostprocessing}).
     */
    public static List<BlockPos> volcar(Cuadro cuadro, net.minecraft.world.level.chunk.ChunkAccess chunk) {
        // [DELTA] (2026-10-26) EL CAMINO EMPAQUETADO SE PUEDE APAGAR. Es el cambio fundamental que
        // el General senala: la celda ya no se escribe bloque a bloque, se empaqueta en `long[]` y
        // `instalarEmpaquetada` la instala ENTERA. Ahi las coordenadas ya NO son `x + 16z + 256y`:
        // son aritmetica de bits (`indice * bits`, `>> 6`, `& 63`) sobre el indice de seccion
        // `((cz*secX+cx)*secY+sy)`. Un error ahi no rompe un bloque: rompe SECCIONES enteras, que es
        // exactamente lo medido (5120 bloques = 16x16x20 en TODAS las columnas de un chunk, y 0 con
        // el coral apagado). El camino bloque-a-bloque (`enSeccion`) sigue intacto: con
        // `-Dorganellium.coral.volcar.empaquetado=false` se usa el, y si el mundo sale limpio, el
        // culpable es el empaquetado. (o_O)
        if (cuadro.secciones() != null && EMPAQUETADO) {
            return volcarEmpaquetado(cuadro, chunk);
        }
        List<BlockPos> fluidos = new ArrayList<>();
        int baseX = chunk.getPos().getMinBlockX();
        int baseZ = chunk.getPos().getMinBlockZ();
        if (baseX < cuadro.startX() || baseX + 15 >= cuadro.startX() + cuadro.blocksX()
                || baseZ < cuadro.startZ() || baseZ + 15 >= cuadro.startZ() + cuadro.blocksZ()) {
            throw new IllegalArgumentException("el chunk " + chunk.getPos() + " no cae dentro del "
                    + "cuadro de la celda [" + cuadro.startX() + ".."
                    + (cuadro.startX() + cuadro.blocksX() - 1) + "] x [" + cuadro.startZ() + ".."
                    + (cuadro.startZ() + cuadro.blocksZ() - 1) + "] (o_O)");
        }
        int xBase = baseX - cuadro.startX();
        int zBase = baseZ - cuadro.startZ();
        for (int ySeccion = chunk.getMinSection() * 16;
                ySeccion <= (chunk.getMaxSection() - 1) * 16; ySeccion += 16) {
            if (ySeccion + 15 < cuadro.startY()
                    || ySeccion > cuadro.startY() + cuadro.blocksY() - 1) {
                continue;
            }
            LevelChunkSection seccion = chunk.getSection(chunk.getSectionIndex(ySeccion));
            enSeccion(cuadro, seccion, xBase, ySeccion, zBase, fluidos);
        }
        return fluidos;
    }

    /**
     * [DELTA] (2026-10-23) EL VOLCADO DE UNA CELDA EMPAQUETADA: una asignacion por seccion.
     *
     * <p><b>ESTA ES LA ETAPA QUE SE COME EL COSTE</b> y por eso se hace asi: el formato de la
     * seccion ({@code long[]} con los ids de la paleta) ES el del juego, que la GPU ya produce.
     * La CPU no recorre ni un bloque: envuelve los longs, pone la paleta y asigna.
     *
     * <p>[DELTA] (2026-10-28) VISIBLE para {@link OrganelliumNoiseVolcado}: el volcado por secciones
     * ({@code organellium.noise.volcado}) tiene que poder usar el MISMO memcpy en vez de escribir una
     * segunda version del recorrido de secciones (una copia de mas es una copia que se puede
     * desincronizar). (o_O)
     */
    public static List<BlockPos> volcarEmpaquetado(Cuadro cuadro, net.minecraft.world.level.chunk.ChunkAccess chunk) {
        Empaquetado e = cuadro.secciones();
        int baseX = chunk.getPos().getMinBlockX();
        int baseZ = chunk.getPos().getMinBlockZ();
        if (baseX < cuadro.startX() || baseZ < cuadro.startZ()) {
            throw new IllegalArgumentException("el chunk " + chunk.getPos() + " no cae dentro del "
                    + "cuadro [" + cuadro.startX() + ".." + (cuadro.startX() + cuadro.blocksX() - 1)
                    + "] x [" + cuadro.startZ() + ".." + (cuadro.startZ() + cuadro.blocksZ() - 1)
                    + "] (o_O)");
        }
        int cx = (baseX - cuadro.startX()) / 16;
        int cz = (baseZ - cuadro.startZ()) / 16;
        List<BlockState> estados = cuadro.paleta().estados();
        boolean[] esFluido = new boolean[estados.size()];
        for (int i = 0; i < esFluido.length; i++) {
            esFluido[i] = !estados.get(i).getFluidState().isEmpty();
        }
        List<BlockPos> fluidos = new ArrayList<>();
        int porSeccion = chunk.getSectionsCount();
        int aire = cuadro.paleta().buscar(net.minecraft.world.level.block.Blocks.AIR
                .defaultBlockState());
        for (int sy = 0; sy < e.secY(); sy++) {
            int indices = chunk.getSectionIndex(cuadro.startY() + sy * 16);
            if (indices < 0 || indices >= porSeccion) {
                continue;
            }
            int sec = e.seccion(cx, cz, sy);
            LevelChunkSection seccion = chunk.getSection(indices);
            if (seccion == null) {
                continue;   // no deberia: el constructor de ChunkAccess las crea todas
            }
            // AIRE SOBRE AIRE NO SE INSTALA: si la seccion del cuadro es uniforme de aire y la del
            // chunk ya lo esta, no hay nada que hacer (antes lo saltaba `soloAire`; al pasar a
            // secciones empaquetadas el salteo se perdio y `seccionesAire` se quedo en 0).
            if (e.uniforme()[sec] == aire && seccion.hasOnlyAir()) {
                SECCIONES_AIRE.incrementAndGet();
                continue;
            }
            // [DELTA] (2026-10-26) SONDA DEL TOPE: que pasa con las secciones de arriba. Si el
            // campo es AIRE y la seccion del chunk ya es AIRE, el salteo deberia dispararse; si no
            // se dispara y se instala, el tope entero se vuelve solido (medido: 5120 bloques =
            // 16x16x20 en TODAS las columnas de un chunk, y 0 con el coral apagado). (o_O)
            if (SONDA_TOPE && cuadro.startY() + sy * 16 >= 288 && SONDA_TOPE_N.incrementAndGet() <= 24) {
                org.slf4j.LoggerFactory.getLogger("Organellium-Coral").info(
                        "[W-GPU volcar] chunk({},{}) sy={} (y={}) sec={} uniforme={} aire={}"
                                + " hasOnlyAir={} bits={} longsPorSeccion={} longsTotal={}",
                        chunk.getPos().x, chunk.getPos().z, sy, cuadro.startY() + sy * 16, sec,
                        e.uniforme()[sec], aire, seccion.hasOnlyAir(), e.bits(),
                        e.longsPorSeccion(), e.longsTotales());
            }
            instalarEmpaquetada(seccion, estados, e, sec);
            // [DELTA] (2026-10-23) EL CHUNK TIENE QUE QUEDAR MARCADO COMO MODIFICADO.
            // POR QUE (esto es "lo que jodio el volcado"): escribir `seccion.states.data` NO pasa por
            // `setBlockState`, y era `ProtoChunk.setBlockState` quien ponia `unsaved = true`. Sin
            // esta linea el terreno que escribimos puede NO GUARDARSE (el chunk se considera
            // limpio) => al recargar, se regenera o queda vacio. Es un bug silencioso: en memoria
            // todo se ve bien. (o_O)
            chunk.setUnsaved(true);
            if (e.fluidoCuenta()[sec] > 0) {
                marcarFluidos(cuadro, e, sec, cx, cz, sy, esFluido, fluidos,
                        e.fluidoCuenta()[sec]);
            }
        }
        return fluidos;
    }

    /** [DELTA] La paleta de vanilla para el ancho en bits que el propio juego espera leer. */
    static PalettedContainer.Configuration<BlockState> configuracion(int estados) {
        int i = Mth.ceillog2(Math.max(1, estados));
        return PalettedContainer.Strategy.SECTION_STATES.getConfiguration(REGISTRO, i);
    }

    /** [DELTA] El ancho en bits con el que vanilla SERIALIZA una seccion con N estados. */
    public static int bitsDe(int estados) {
        return configuracion(estados).bits();
    }

    private static final net.minecraft.core.IdMap<BlockState> REGISTRO =
            net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY;

    /**
     * [DELTA] Instala la seccion desde los longs de la GPU.
     *
     * <p><b>EL ANCHO EN BITS NO ES LIBRE</b>: al LEER, vanilla deduce la paleta del byte de bits
     * ({@code Strategy.getConfiguration}). Escribir 1, 2 o 3 bits hace que el lector construya una
     * paleta de 4 y los longs no cuadren =&gt; el chunk se corrompe al guardarlo. Por eso el ancho
     * sale de {@link #configuracion(int)} (0 = valor unico, 4 = lineal, 5..8 = hashmap), que es
     * exactamente lo que hace {@code calculateBitsForSerialization}. (o_O)
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void instalarEmpaquetada(LevelChunkSection seccion, List<BlockState> estados,
                                            Empaquetado e, int sec) {
        instalarEn(seccion.states, estados, e, sec);
        // Las cuentas de `recalcBlockCounts` (4.096 `get` por seccion), ya contadas en la GPU.
        seccion.nonEmptyBlockCount = (short) e.noAire()[sec];
        seccion.tickingBlockCount = (short) e.ticking()[sec];
        seccion.tickingFluidCount = (short) e.tickingFluido()[sec];
    }

    /**
     * [DELTA] La instalacion sobre el CONTENEDOR (sin la seccion): es la pieza que se prueba en la
     * puerta, porque el riesgo real es que la paleta y los longs no cuadren.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static void instalarEn(PalettedContainer<BlockState> contenedor, List<BlockState> estados,
                                  Empaquetado e, int sec) {
        int uni = e.uniforme()[sec];
        if (uni >= 0) {
            // Seccion UNIFORME: el caso barato de vanilla (0 bits, UNA entrada, cero memoria).
            // `ZeroBitStorage` es inmutable, pero NO es un problema: el primer `set` con otro
            // bloque pasa por `HashMapPalette.idFor` -> `resizeHandler.onResize` -> el contenedor
            // reconstruye el Data con la configuracion del strategy. (Antes se pasaba un
            // `(id, st) -> id` de no-op y por eso reventaba: la landmine del 2026-10-22.)
            PalettedContainer.Configuration<BlockState> conf =
                    new PalettedContainer.Configuration<>(PalettedContainer.Strategy
                            .SINGLE_VALUE_PALETTE_FACTORY, 0);
            net.minecraft.world.level.chunk.Palette<BlockState> paleta = conf.factory()
                    .create(0, REGISTRO, contenedor, List.of(estados.get(uni)));
            contenedor.data = new PalettedContainer.Data<>(conf,
                    new net.minecraft.util.ZeroBitStorage(4096), paleta);
            return;
        }
        int bits = e.bits();
        int longs = e.longsPorSeccion();
        long[] raw = new long[longs];
        // [DELTA] MEMORIA (2026-12-14): el offset vive DENTRO del chunk, no en la celda entera. (o_-)
        System.arraycopy(e.longsDeSeccion(sec), (sec % e.secY()) * longs, raw, 0, longs);
        PalettedContainer.Configuration<BlockState> conf = configuracion(estados.size());
        if (conf.bits() != bits) {
            throw new IllegalStateException("el ancho empaquetado (" + bits + ") no es el que "
                    + "vanilla espera para " + estados.size() + " estados (" + conf.bits()
                    + "): el chunk se corromperia al guardarse (o_O)");
        }
        net.minecraft.world.level.chunk.Palette<BlockState> paleta = conf.factory()
                .create(bits, REGISTRO, contenedor, estados);
        contenedor.data = new PalettedContainer.Data<>(conf,
                new net.minecraft.util.SimpleBitStorage(bits, 4096, raw), paleta);
    }

    /** [DELTA] Las posiciones de fluido de una seccion (vanilla las necesita para el post-proceso). */
    private static void marcarFluidos(Cuadro cuadro, Empaquetado e, int sec, int cx, int cz, int sy,
                                      boolean[] esFluido, List<BlockPos> out, int cuantos) {
        int bits = e.bits();
        int vpl = 64 / bits;
        long mascara = (1L << bits) - 1L;
        // [DELTA] MEMORIA (2026-12-14): base dentro del chunk de la seccion (o_-)
        int base = (sec % e.secY()) * e.longsPorSeccion();
        long[] longsSec = e.longsDeSeccion(sec);
        int x0 = cuadro.startX() + cx * 16;
        int z0 = cuadro.startZ() + cz * 16;
        int y0 = cuadro.startY() + sy * 16;
        int puestos = 0;
        for (int i = 0; i < 4096 && puestos < cuantos; i++) {
            int id = (int) ((longsSec[base + i / vpl] >>> ((i % vpl) * bits)) & mascara);
            if (id < esFluido.length && esFluido[id]) {
                out.add(new BlockPos(x0 + (i & 15), y0 + (i >> 8), z0 + ((i >> 4) & 15)));
                puestos++;
            }
        }
    }

    /** [DELTA] El id de un estado dentro de una seccion (para las puertas y el diagnostico). */
    public static int idDeBloque(PalettedContainer<BlockState> contenedor, int x, int y, int z,
                                 Paleta paleta) {
        return paleta.buscar(contenedor.get(x, y, z));
    }

    /**
     * [DELTA] La PALETA de un mundo: los bloques base del coral + TODOS los que las reglas de
     * superficie pueden colocar (sembrarla con los dos evita que una regla quede sin id y la
     * superficie salga generica sin que nadie lo note).
     */
    public static Paleta paletaDeMundo(Object reglas) {
        Paleta p = new Paleta();
        p.id(net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        p.id(net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        p.id(net.minecraft.world.level.block.Blocks.WATER.defaultBlockState());
        p.id(net.minecraft.world.level.block.Blocks.LAVA.defaultBlockState());
        p.id(net.minecraft.world.level.block.Blocks.DEEPSLATE.defaultBlockState());
        for (BlockState estado : OrganelliumCoralReglas.estadosDeLasReglas(reglas)) {
            if (p.tamano() <= 255) {
                p.id(estado);
            }
        }
        return p;
    }
}
