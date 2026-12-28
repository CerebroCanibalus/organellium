// [DELTA] L1 (2026-10-19): grilla de ocupacion de voxeles -- EL SUSTRATO de la luz.
// Es el prerequisito de DOS fases: L2 (DDA/sombras) y L5 (propagacion coloreada).
// Ver docs/plans/luz-fases.md.
//
// DISEÑO (lo que importa, en orden):
//  1) POBLADO PEREZOSO: la seccion se construye la PRIMERA vez que se consulta, no al cargar el
//     chunk. Motivo: el chunk se carga siempre, la luz se consulta solo cerca del jugador. Construir
//     al cargar seria pagar 4096 getBlockState por seccion del mundo entero (la mayoria nunca leidas).
//  2) PRESUPUESTO ACOTADO: 512 B por seccion no es gratis si se guarda el mundo entero. La cache
//     tiene tope y eviccion. Sin esto, esto es una fuga de memoria con forma de feature.
//  3) BITMASK, no volumen: 16^3 bits = 4096 bits = 64 longs = 512 B por seccion. Un volumen denso de
//     bytes seria 8x mas grande para la misma informacion (un voxel es solido o no lo es).
//
// LO QUE FALTA (y por que esta fase NO esta terminada sin eso):
//  - El bitmask tiene que LLEGAR AL SHADER (SSBO) y ser LEIDO. Una grilla que nunca se leyo es
//    exactamente lo que no vale nada (leccion del proyecto). El SSBO ya existe en el backend:
//    StorageBuffer.java + LodCulling:271-274.
//  - INVALIDACION en cambio de bloque: hoy `invalidate` existe pero nadie la llama. Sin cablear, poner
//    un bloque deja la grilla vieja y las sombras lo atraviesan. (T^T)  <- hueco conocido, no olvido
package team.visceral.organellium.render.lighting;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.VoxelShape;
// [DELTA] L1: ChunkStatus vive en `.chunk.status.` desde 1.20.5 (antes en `.chunk.`). Medido: el build
// fallo con "cannot find symbol" en las DOS referencias cuando apuntaba al paquete viejo. (^_^;)
import net.minecraft.world.level.chunk.status.ChunkStatus;

/**
 * Bitmask de solidez por seccion de 16x16x16.
 *
 * <p>Una seccion = {@value #LONGS_PER_SECTION} longs = {@value #BYTES_PER_SECTION} bytes. El bit de un
 * voxel local {@code (x,y,z)} es {@code idx = (y << 8) | (z << 4) | x} (x el mas rapido: recorrer un
 * plano YZ salta 16 longs, recorrer un plano XY salta 1).
 *
 * <p><b>⊘es thread-safe</b>: se construye y se lee desde el hilo de render. El nivel de cliente es
 * seguro de leer ahi (los datos de chunk son inmutables una vez cargados).
 */
public final class VoxelOccupancy {

    /**
     * [DELTA] (2026-11-14) DOS BITS POR VOXEL, NO UN BIT.
     *
     * <p><b>QUE CAMBIA Y POR QUE.</b> Antes un voxel era solido o no lo era (`canOcclude`). Con eso,
     * una CAPA DE NIEVE (1/8 de bloque) tapaba la luz como un bloque entero y una LOSA (1/2) tambien
     * => el General lo reporto: <i>"LUMINA los toma como bloques completos"</i>. Ahora cada voxel
     * guarda una OPACIDAD de 4 niveles (0..3) y el march la multiplica por celda cruzada: una capa
     * de nieve atenua, no bloquea. (o_O)</p>
     *
     * <p><b>EL PRECIO.</b> 4096 voxeles x 2 bits = 8192 bits = 128 longs = 1 KB por seccion (el
     * doble de los 512 B de antes). La cache baja de 8192 a 2048 secciones => 2 MB, que es MENOS que
     * los 4 MB de la version de un bit. El buffer de GPU pasa de 128 KB a 256 KB. (o_-)</p>
     */
    public static final int LONGS_PER_SECTION = 128;
    /** 128 longs x 8 bytes = 1024 B por seccion. */
    public static final int BYTES_PER_SECTION = LONGS_PER_SECTION * 8;

    /**
     * [DELTA] (2026-11-14) LOS CUATRO NIVELES DE OPACIDAD.
     *
     * <p>El codigo sale de la GEOMETRIA del bloque (el volumen de su forma), no de
     * `state.canOcclude()`, que solo dice "tapa o no tapa". Ver {@link #codigoPorVolumen}. (o_-)</p>
     */
    public static final int NADA = 0;
    public static final int FINO = 1;
    public static final int MEDIO = 2;
    public static final int OPACO = 3;

    /**
     * [DELTA] (2026-11-14) LA TRANSMITANCIA POR CELDA, EN 0..255 (punto fijo).
     *
     * <p>Entera a proposito: el horneado se compara contra el espejo de CPU con un checksum EXACTO
     * (sonda `[FieldProbe]`), y con floats la comparacion seria una tolerancia, que es justo lo que
     * esconde el bug. El espejo GLSL usa los MISMOS cuatro numeros
     * (`organellium_occlusion.glsl`, `ORG_TRANS`). (o_O)</p>
     *
     * <p>Los valores: 255 = no atenua; 232 = un bloque fino (capa de nieve, ~9 %); 128 = medio
     * bloque (losa, escalera: la mitad del volumen); 0 = cubo lleno (tapa). (o_-)</p>
     */
    public static final int[] TRANSMITANCIA = {255, 232, 128, 0};

    private static final int SIDE = 16;
    private static final int SIDE_MASK = SIDE - 1;

    /** Seccion vacia compartida: ⊘se asigna un arreglo por seccion de aire. */
    private static final long[] EMPTY = new long[LONGS_PER_SECTION];

    private static final Long2ObjectMap<long[]> SECTIONS = new Long2ObjectOpenHashMap<>();

    /** El tope ya resuelto (0 = todavia no se pregunto). (o_-) */
    private static int budgetResuelto;

    /**
     * [DELTA] LUMINA (2026-11-30) <b>EL TOPE SE DERIVA DE LA CAJA, NO SE CABLEA.</b>
     *
     * <p><b>EL DEFECTO QUE CIERRA</b>: el tope estaba cableado en <b>2048</b> mientras el anillo
     * tiene {@code SLOTS} = 8000 posiciones, y cada pasada del barrido pide las 8000. Con la cache
     * por debajo del anillo, una pasada completa son ~6000 lecturas del MUNDO (4096
     * {@code getBlockState} cada una) y el barrido no puede dejar la caja al dia nunca. Es la MISMA
     * enfermedad que la landmine 210 (un tope a mano que envejece con la caja), un nivel mas abajo.
     * MEDIDO en la partida del 30-11: {@code sinDato=7146/8000}, {@code hit=12,3 %} del cache de
     * disco y {@code horneados=75296} para 8000 secciones (9 re-horneados cada una).</p>
     *
     * <p>Se resuelve TARDE (no en un {@code static final}) para no depender del orden de
     * inicializacion de las dos clases. {@code SLOTS} es constante de compilacion, asi que no
     * dispara la inicializacion de {@code VoxelOccupancyBuffer}. (o_O)</p>
     */
    static int budget() {
        if (budgetResuelto <= 0) {
            int derivado = VoxelOccupancyBuffer.SLOTS + VoxelOccupancyBuffer.SLOTS / 4;
            budgetResuelto = Math.max(256,
                    Integer.getInteger("organellium.light.occupancy.budget", derivado));
        }
        return budgetResuelto;
    }

    /** Kill-switch (patron del proyecto: prefijo `?` = default TRUE, `-D...=false` lo apaga). */
    /**
     * [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): EL CRISTAL TINE (default ON).
     *
     * <p>Gobierna las DOS mitades de la misma idea: el codigo de ocupacion del cristal (para que el
     * rayo lo vea) y la marca del albedo (para que el color viaje). Apagado, el motor vuelve al
     * comportamiento de antes -el cristal es aire y no tine nada- y eso es el brazo de A/B.</p>
     */
    public static final boolean CRISTAL =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.light.cristal", true);

    /**
     * [DELTA] LUMINA 2.0 P10b-1 (2026-11-18, noche): **EL TINTE, MEDIDO Y ENCENDIDO.**
     *
     * <p>La ATENUACION de arriba es una correccion (el cristal no es el vacio; el vidrio tenido de
     * vanilla no deja pasar la luz y aqui se colaba entera). El TINTE es la mejora: la luz que cruza
     * un cristal de color sale con SU color.</p>
     *
     * <p><b>MEDIDO el 19-11</b> (sala partida en dos por una pared de cristal AZUL, UNA antorcha
     * detras, camara lateral para tener los dos lados en el mismo encuadre):</p>
     * <pre>
     *            luma     dominancia AZUL   dominancia ROJA
     *  tinte ON   0,0703      -0,0281           0,0128
     *  tinte OFF  0,1572      -0,0789           0,0406
     *             -55,3 %     +0,0507           -0,0278
     * </pre>
     *
     * <p>O sea: la luz que cruza el cristal <b>pierde el ambar y gana azul</b>, y el cuarto se
     * oscurece a la mitad. Las dos cosas son fisica de filtro: un cristal de color ABSORBE lo que no
     * deja pasar. El oscurecimiento NO es un defecto.</p>
     *
     * <p><b>POR QUE EL PRIMER INTENTO (cristal ROJO) NO LO DEMOSTRO</b>: la antorcha ya es ambar, y
     * ambar filtrado por rojo sigue pareciendo ambar. El color del A/B tiene que cambiar la ESCALA
     * del efecto (landmine 156). Y hacia falta la camara lateral: de frente solo se ve un lado.</p>
     *
     * <p><b>LO QUE ESTE TINTE NO HACE, y hay que decirlo</b>: el campo guarda UN color por muestra y
     * manda la fuente que mas aporta (L27), asi que donde la luz viene de una fuente DIRECTA esa luz
     * gana y el tinte no se ve; y el cielo es el lightmap de vanilla, que no pasa por este camino =>
     * una ventana de colores a la luz del dia no se tine. Tenerlo para el cielo pide acumular
     * irradiancia POR CANAL (un `sum`, no un `max`): es un cambio del formato del texel (P2/P11).</p>
     */
    public static volatile boolean TINTE =
            team.visceral.organellium.glue.config.OrganelliumFlags.getBoolean(
                    "organellium.light.cristal.tinte", true);

    /**
     * [DELTA] (2026-11-19) **EL TINTE SE ENCIENDE Y SE APAGA EN CALIENTE.**
     *
     * <p>Era {@code static final}: el A/B se hacia con DOS ARRANQUES del cliente y eso, ademas de
     * costar el doble, metia un efecto de orden que se comio una conclusion entera -el primer brazo
     * corre con el mundo recien creado y el campo a medio hornear, y salia "mas oscuro" siempre, se
     * cambiara lo que se cambiara (medido: dos corridas con la MISMA configuracion diferian un 19 %
     * de luma)-. La landmine 138 ya lo decia: para efectos finos hace falta un interruptor EN
     * CALIENTE, misma sesion y mismo estado del mundo.</p>
     *
     * <p>Cambiar el flag NO basta: el color viaja en el alfa del albedo ({@link SectionAlbedo}) y el
     * campo esta horneado. El comando llama tambien a {@code ReseteoNivel.refrescar}, que invalida
     * los sellos (se re-escribe el albedo de las 256 secciones) y tira los tiles y el cache, asi que
     * el campo se rehornea con el tinte nuevo. (o_-)</p>
     */
    public static void setTinte(boolean on) {
        TINTE = on;
        // [DELTA] (2026-11-19, T3-y): el flag entra en la huella del cache, asi que la memorizada
        // deja de valer. Sin esto, el A/B en caliente serviria los tiles del estado anterior y el
        // efecto medido seria el del brazo de antes (medido: brazo OFF azul marino por el cache). (x_x)
        team.visceral.organellium.render.lighting.OrganelliumFieldCache.invalidarHuella();
    }

    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.occupancy", "true"));

    // --- telemetria: lo que permite decir "esto se leyo" en vez de "esto compila" ---
    private static long queries;
    private static long builds;
    private static long evictions;

    // [DELTA] LUMINA PERF (2026-12-02): POR QUE NO HABIA DATO, POR SEPARADO.
    // `sinChunk` puede contestar manana (el chunk llega); `fueraAltura` no contestara NUNCA (la
    // seccion esta fuera del mundo). Antes se contaban juntas en `reintentosGrilla` y no se sabia
    // cual de las dos hacia el churn. (o_-)
    private static long sinChunk;
    private static long fueraAltura;

    /** [DELTA] LUMINA PERF (2026-12-02): los dos motivos de "no hay rejilla". (o_-) */
    public static final int REJILLA_DATO = 0;
    /** El chunk de esa columna no esta cargado ahora mismo: puede llegar. (o_-) */
    public static final int REJILLA_SIN_CHUNK = 1;
    /** La seccion esta fuera de la altura del mundo: aire por definicion, no reintentar. (o_-) */
    public static final int REJILLA_FUERA = 2;

    private static int solidBits;

    /** Observador para la eviccion por distancia. Lo fija el trabajo por frame. */
    private static double viewerX;
    private static double viewerY;
    private static double viewerZ;
    private static boolean hasViewer;

    private VoxelOccupancy() {
    }

    /**
     * @return {@code true} si el bloque en esa posicion de MUNDO tapa la luz del todo (codigo
     *         {@link #OPACO}).
     */
    public static boolean isSolid(LevelReader level, int x, int y, int z) {
        return opacidad(level, x, y, z) >= OPACO;
    }

    /**
     * [DELTA] (2026-11-14) LA OPACIDAD DE UN BLOQUE DEL MUNDO, en 0..3.
     *
     * <p>Es la consulta nueva del motor: `isSolid` es solo `>= OPACO`. El march de oclusion la usa
     * para ATENUAR (una losa deja pasar la mitad) en vez de para cortar en seco. (o_-)</p>
     */
    public static int opacidad(LevelReader level, int x, int y, int z) {
        if (!ENABLED) {
            return NADA;
        }
        queries++;
        long[] section = section(level, SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        if (section == null || section == EMPTY) {
            return NADA;
        }
        int idx = ((y & SIDE_MASK) << 8) | ((z & SIDE_MASK) << 4) | (x & SIDE_MASK);
        return (int) ((section[idx >>> 5] >>> ((idx & 31) * 2)) & 3L);
    }

    /** uint32 por seccion: 8192 bits / 32. El shader lee `uint`, ⊘`uint64`. */
    public static final int WORDS32_PER_SECTION = 256;

    /**
     * Copia una seccion como WORDS DE 32 BITS (lo que lee el shader).
     *
     * <p>Por que ⊘se manda el {@code long[]} directo: GLSL **⊘tiene uint de 64 bits en core**; mandar
     * longs obligaria a la extension de aritmetica de 64 bits a cambio de nada. El par
     * {@code (int) w} / {@code (int)(w >>> 32)} es la vista little-endian del long, que es lo que un
     * arreglo de {@code uint} ve del otro lado.
     *
     * <p>[DELTA] (2026-11-14): son 256 palabras (2 bits por voxel, 16 voxeles por palabra), no 128.
     * El empaquetado del shader es {@code word = idx >> 4} y {@code shift = (idx & 15) * 2}, que cae
     * exactamente en la mitad baja/alta de cada long. (o_-)</p>
     *
     * @return {@code false} si la seccion ⊘esta disponible (chunk ⊘cargado)
     */
    public static boolean copySection32(LevelReader level, int sx, int sy, int sz, int[] out) {
        return copySection32Estado(level, sx, sy, sz, out) != REJILLA_SIN_CHUNK;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02) <b>LA REJILLA DE UNA SECCION, CON TRES RESPUESTAS EN VEZ DE DOS.</b>
     *
     * <p><b>POR QUE</b>: pedir la rejilla contestaba si/no, y el "no" mezclaba dos cosas que no se
     * parecen en nada:</p>
     * <ul>
     *   <li><b>el chunk no ha llegado todavia</b> => hay que reintentar (llegara);</li>
     *   <li><b>la seccion esta FUERA de la altura del mundo</b> (por encima de 320 o por debajo de -64)
     *       => no va a llegar NUNCA: es aire por definicion.</li>
     * </ul>
     *
     * <p>Las dos se reintentaban igual, asi que la caja pasaba la vida pidiendo secciones que jamas
     * pueden contestar. MEDIDO en la entrada al mundo (02-12): <b>489.557 reintentos en 30 s</b> y
     * 4-8 ms por frame de barrido. Con la distincion, las de fuera se declaran VACIAS Y LISTAS (sello
     * puesto, rejilla a cero, sin reintento) y solo las del chunk que falta se esperan. (x_x)</p>
     */
    public static int copySection32Estado(LevelReader level, int sx, int sy, int sz, int[] out) {
        // La seccion esta fuera de la altura del mundo: rejilla VACIA y definitiva. Es la misma
        // respuesta que daria una seccion de aire, y es la verdad: ahi no hay nada.
        final boolean fuera = level.isOutsideBuildHeight(sy << 4);
        final long[] sec = fuera ? null : section(level, sx, sy, sz);
        final int estado = estadoRejilla(fuera, sec != null);
        if (estado == REJILLA_FUERA) {
            java.util.Arrays.fill(out, 0);
            fueraAltura++;
            return estado;
        }
        if (estado == REJILLA_SIN_CHUNK) {
            sinChunk++;
            return estado;
        }
        for (int i = 0; i < LONGS_PER_SECTION; i++) {
            long w = sec[i];
            out[i * 2] = (int) w;
            out[i * 2 + 1] = (int) (w >>> 32);
        }
        return REJILLA_DATO;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): la DECISION, como funcion pura (para el gate).
     *
     * <p>El orden importa: una seccion fuera del mundo TAMPOCO tiene chunk, y si se preguntara
     * primero por el chunk caeria en "esperar" para siempre. Fuera del mundo manda. (o_-)</p>
     */
    static int estadoRejilla(boolean fueraDelMundo, boolean haySeccion) {
        if (fueraDelMundo) {
            return REJILLA_FUERA;
        }
        return haySeccion ? REJILLA_DATO : REJILLA_SIN_CHUNK;
    }

    /** @return la seccion (construida si hacia falta), o {@code null} si el chunk no esta cargado. */
    private static long[] section(LevelReader level, int sx, int sy, int sz) {
        long key = SectionPos.asLong(sx, sy, sz);
        long[] cached = SECTIONS.get(key);
        if (cached != null) {
            return cached;
        }
        long[] built = build(level, sx, sy, sz);
        if (built == null) {
            // el chunk no esta cargado: ⊘se cachea el fallo (el chunk puede llegar despues).
            return null;
        }
        if (SECTIONS.size() >= budget()) {
            evictFarthest();
        }
        SECTIONS.put(key, built);
        builds++;
        if (built != EMPTY) {
            // [DELTA] (2026-11-14): con 2 bits por voxel ya no vale `Long.bitCount` (contaria codigos
            // de 2 bits como si fueran bits sueltos). Se cuentan los VOXELES que tapan algo. (o_-)
            for (int i = 0; i < built.length; i++) {
                long w = built[i];
                while (w != 0L) {
                    if ((w & 3L) != 0L) {
                        solidBits++;
                    }
                    w >>>= 2;
                }
            }
        }
        return built;
    }

    /** Construye la seccion leyendo el chunk del nivel. Devuelve {@link #EMPTY} si no hay nada que tape. */
    private static long[] build(LevelReader level, int sx, int sy, int sz) {
        // [DELTA] LUMINA (2026-10-21): LAS SOMBRAS DE BLOQUES OFF = la grilla de solidez va VACIA
        // => `solidRel` (el include compartido) no encuentra nada solido => NINGUN compute ocluye
        // (ni el near tier, ni el far tier, ni el rebote, ni el splat dinamico) => la luz atraviesa
        // los muros (luz plana).
        //
        // POR QUE ESTE PUNTO Y NO OTRO: la grilla de solidez es la UNICA fuente de oclusion de todo
        // el motor (los 5 computes leen el MISMO include, `organellium_occlusion.glsl`) => vaciarla
        // aqui apaga las sombras de bloques de una vez, sin tocar ningun shader y sin desincronizar
        // el espejo de CPU (`VoxelOcclusion`, que usa ESTA MISMA cache).
        if (!team.visceral.organellium.glue.config.LuminaConfig.blockShadowsEnabled()) {
            return EMPTY;
        }
        // [DELTA] LUMINA PERF (2026-12-01): el chunk SIN ESPERAR. `getChunk(..., false)` no pide el
        // chunk pero si lo espera cuando esta generandose, y eso se paga en el hilo de render (el
        // pico de 40 ms del A/B corto cayo en la ventana en la que el mundo generaba). (x_x)
        LevelChunk chunk = ChunksCargados.de(level, sx, sz, 0);
        // [DELTA] S1-diag (2026-12-16): las primeras peticiones, con el origen de la caja delante.
        if (VoxelOccupancyBuffer.diagPedidos < 8 && VoxelOccupancyBuffer.originSx() != Integer.MIN_VALUE) {
            VoxelOccupancyBuffer.diagPedidos++;
            net.vulkanmod.Initializer.LOGGER.info(
                    "[grilla] pedido seccion=({},{},{}) origen=({},{},{}) chunk={}",
                    sx, sy, sz, VoxelOccupancyBuffer.originSx(), VoxelOccupancyBuffer.originSy(),
                    VoxelOccupancyBuffer.originSz(), chunk != null);
        }
        if (chunk == null) {
            return null;
        }
        int index = level.getSectionIndexFromSectionY(sy);
        if (index < 0 || index >= chunk.getSectionsCount()) {
            return null;
        }
        LevelChunkSection sec = chunk.getSection(index);
        if (sec == null || sec.hasOnlyAir()) {
            return EMPTY;
        }
        // [DELTA] LUMINA PERF (2026-12-03) **LA SECCION UNIFORME CUESTA O(1), NO 4.096 LECTURAS.**
        //
        // MEDIDO en la partida del General (03-12): la rejilla costaba `pico=26-60 ms` con 4-7
        // secciones (6-15 ms por seccion) y `grillaBuilds=19.504` en 7 min. La mayoria de esas
        // secciones son UN SOLO ESTADO (piedra/deepslate bajo tierra, o aire): leer 4.096 bloques
        // para escribir el mismo codigo 4.096 veces es trabajo tirado. Se detecta con la PALETA
        // (`maybeHas(s != primero)` es O(paleta), 1-3 entradas) y se llena el long[] de golpe.
        // Si la paleta tiene mas de un estado se cae al camino de siempre (nada se pierde). (^o^)
        BlockState primero = sec.getBlockState(0, 0, 0);
        if (!sec.getStates().maybeHas(s -> s != primero)) {
            int codigo = codigoDe(primero, level, sx << 4, sy << 4, sz << 4);
            if (codigo == NADA) {
                return EMPTY;
            }
            long packed = 0L;
            for (int i = 0; i < 32; i++) {
                packed |= (long) codigo << (i * 2);
            }
            long[] uniforme = new long[LONGS_PER_SECTION];
            java.util.Arrays.fill(uniforme, packed);
            return uniforme;
        }
        long[] out = new long[LONGS_PER_SECTION];
        boolean any = false;
        // [DELTA] LUMINA PERF (2026-12-21): CACHE DEL ULTIMO ESTADO. En una seccion real hay rachas
        // largas del mismo bloque (piedra, tierra, aire): comparar por IDENTIDAD y reusar el codigo
        // evita `codigoDe` (instanceof, `is`, HashMap) en cada uno de los 4.096 bloques. Solo vale
        // para estados sin dependencia de posicion: un `EntityBlock` se reclasifica siempre. (^o^)
        BlockState ultimoEstado = null;
        int ultimoCodigo = NADA;
        boolean ultimoDependeDelMundo = true;
        for (int y = 0; y < SIDE; y++) {
            for (int z = 0; z < SIDE; z++) {
                for (int x = 0; x < SIDE; x++) {
                    BlockState state = sec.getBlockState(x, y, z);
                    int codigo;
                    if (state == ultimoEstado && !ultimoDependeDelMundo) {
                        codigo = ultimoCodigo;
                    } else {
                        codigo = codigoDe(state, level, (sx << 4) + x, (sy << 4) + y, (sz << 4) + z);
                        ultimoEstado = state;
                        ultimoCodigo = codigo;
                        ultimoDependeDelMundo =
                                state.getBlock() instanceof net.minecraft.world.level.block.EntityBlock;
                    }
                    if (codigo != NADA) {
                        int idx = (y << 8) | (z << 4) | x;
                        out[idx >>> 5] |= (long) codigo << ((idx & 31) * 2);
                        any = true;
                    }
                }
            }
        }
        return any ? out : EMPTY;
    }

    /**
     * [DELTA] (2026-11-14) LA OPACIDAD DE UN ESTADO, DE 0 A 3, SACADA DE SU GEOMETRIA.
     *
     * <p><b>EL BUG QUE ARREGLA</b> (el reporte del General: "LUMINA toma los medios bloques como
     * bloques completos"): la version de un bit preguntaba `state.canOcclude()`, y una CAPA DE NIEVE
     * responde <b>true</b> (su `canOcclude` es el de por defecto; lo que no es full-block es su
     * FORMA). Resultado: 2/16 de bloque tapaban la luz como un cubo de 16/16. Medido en el codigo de
     * vanilla: `SnowLayerBlock` no llama `noOcclusion()` y su forma es la caja de las capas
     * (`SHAPE_BY_LAYER`), asi que la unica forma correcta de clasificarlo es el VOLUMEN. (o_O)</p>
     *
     * <p><b>LA CLASIFICACION</b> (los mismos cortes para todo el juego, ver {@link #codigoPorVolumen}):
     * vidrio/hojas/agua de planta = 0 (no ocluyen, igual que antes: `canOcclude` en false); cubo
     * lleno = {@link #OPACO}; losa (0,5) y escalera (0,75) = {@link #MEDIO}; capa de nieve, alfombra,
     * valla = {@link #FINO}. La CACHE es por estado: la forma de oclusion de vanilla es funcion del
     * ESTADO (una valla lleva sus conexiones dentro; una losa, su tipo), asi que un estado se
     * clasifica UNA vez. Si algun bloque exotico dependiera del MUNDO, el error seria una atenuacion
     * de mas o de menos en ESE bloque, nunca un hueco. (⌒‿⌒)</p>
     */
    public static int codigoDe(BlockState state, LevelReader level, int x, int y, int z) {
        if (state.isAir()) {
            return NADA;
        }
        // [DELTA] (2026-11-15) EL AGUA ATENUA: ES FINA, NO INVISIBLE.
        //
        // MEDIDO en el codigo (2026-11-15): `WaterBlock` se registra con `noCollission()`, que pone
        // `canOcclude = false` (BlockBehaviour.Properties.noCollission), asi que caia en el `return NADA`
        // de abajo y **no atenuaba NADA**: una antorcha bajo el agua alumbraba el volumen entero a plena
        // intensidad (y el charco no se veia "mojado"). Vanilla la atenua 1 nivel de 15 por bloque
        // (~6,7 %); se clasifica como FINA (9 % por bloque, 232/255), que es el escalon que ya existe y
        // no necesita un quinto codigo (el voxel es de 2 BITS: 0..3, no cabe otro).
        //
        // OJO: esto es una EXCEPCION DECLARADA a la regla del VOLUMEN (el agua no tiene cajas de forma
        // => volumen 0). Se hace a proposito: el agua no se ve por su forma sino por su medio.
        if (state.is(net.minecraft.world.level.block.Blocks.WATER)) {
            return FINO;
        }
        // [DELTA] LUMINA 2.0 P10b-1 (2026-11-18): **EL CRISTAL ATENUA Y TINE.**
        //
        // POR QUE HACE FALTA UN CODIGO Y NO SOLO EL COLOR: el march solo mira las celdas que
        // ATENUAN. El cristal (y el hielo, y el slime) son `HalfTransparentBlock`: no ocluyen, asi
        // que caian en el `return NADA` de abajo y el rayo los CRUZABA SIN VERLOS. Sin codigo no hay
        // donde colgar el tinte. FINO (232/255, ~9 %) es el escalon que ya existe; fisicamente un
        // vidrio no es el vacio (dos hojas de vidrio ya cuestan un 17 %), y no cabe un quinto codigo
        // en un voxel de 2 bits.
        //
        // EL VIDRIO TEÑIDO ES LA EXCEPCION Y VA A OPACO: en vanilla NO deja pasar la luz (es su
        // unica razon de ser) y hasta hoy aqui se colaba entera, porque `noOcclusion()` lo dejaba en
        // NADA. Se arregla de paso.
        //
        // INTERRUPTOR: `organellium.light.cristal=false` deja el comportamiento de antes (NADA y sin
        // tinte) y es el brazo del A/B. Sin el, "el cristal tine" no se puede comparar contra nada.
        if (CRISTAL) {
            if (state.is(net.minecraft.world.level.block.Blocks.TINTED_GLASS)) {
                return OPACO;
            }
            if (state.getBlock() instanceof net.minecraft.world.level.block.HalfTransparentBlock) {
                return FINO;
            }
        }
        // El mismo primer filtro de antes: vidrio, hojas y plantas no son oclusores.
        POS.set(x, y, z);
        if (!state.canOcclude()) {
            // [DELTA] (2026-12-17) **UN BLOQUE CON ENTIDAD TAPA POR SU COLISION, SIN CACHE.**
            // La forma de colision DEPENDE DEL MUNDO Y DE LA POSICION: en un chunk sin cargar sale
            // vacia. MEDIDO con el diagnostico: el primer cofre barrido en un chunk sin cargar daba
            // volumen 1,6e-4 y ese 0 se cacheaba por ESTADO, envenenando a TODOS los cofres. (x_x)
            if (state.getBlock() instanceof net.minecraft.world.level.block.EntityBlock) {
                return codigoPorVolumen(volumenDeForma(state.getCollisionShape(level, POS)));
            }
            return NADA;
        }
        // Cubo lleno: la respuesta de vanilla (`isSolidRender` = canOcclude + forma llena), cacheada
        // en el propio BlockState. Es el caso del 95 % del terreno y no llega a tocar la forma.
        if (state.isSolidRender(level, POS)) {
            return OPACO;
        }
        // [DELTA] (2026-12-17) **UN BLOQUE CON ENTIDAD Y FORMA DE OCLUSION VACIA TAPA POR SU
        // COLISION.** El cofre tiene `canOcclude` TRUE pero su forma de OCLUSION es vacia => caia en
        // NADA y la luz lo cruzaba ENTERO aunque te tape la vista (el General lo reporto). Se toma el
        // MAYOR de las dos formas y NO se cachea (razon arriba). Las hojas, el vidrio, el agua y las
        // plantas no tienen entidad: no cambian. (o_-)
        if (state.getBlock() instanceof net.minecraft.world.level.block.EntityBlock) {
            double v = Math.max(volumenDeForma(state.getOcclusionShape(level, POS)),
                    volumenDeForma(state.getCollisionShape(level, POS)));
            // [DELTA] (2026-12-17) **UN OBJETO SOLIDO CON ENTIDAD BLOQUEA, NO SOLO ATENUA.** El
            // General lo pidio con nombre propio: un cofre es un solido CERRADO (no se ve la luz a
            // traves de el), asi que por encima de medio bloque se trata como OPACO. Lo fino
            // (senal, atril, palanca) sigue por volumen y no tapa. Sin cache: la forma depende del
            // mundo y de la posicion (ver arriba). (o_-)
            return v >= 0.5 ? OPACO : codigoPorVolumen(v);
        }
        Integer cacheado = CODIGOS.get(state);
        if (cacheado != null) {
            return cacheado;
        }
        int codigo = codigoPorVolumen(volumenDeForma(state.getOcclusionShape(level, POS)));
        CODIGOS.put(state, codigo);
        return codigo;
    }

    /**
     * [DELTA] LUMINA 2.0 P10b-1 (2026-11-19): **EL INDICE DE TINTE DE ESTE BLOQUE** (-1 = no tine).
     *
     * <p><b>EL BUG QUE ARREGLA, y era de una linea</b>: la version anterior pedia
     * {@code state.getMapColor(level, pos)} y exigia {@code color.col != 0}. Para el cristal de color
     * ese {@code MapColor} es <b>NONE (0)</b>: {@code StainedGlassBlock} NO sobreescribe
     * {@code getMapColor} y el default de {@code BlockBehaviour.Properties} es {@code MapColor.NONE}
     * (verificado en el vanilla desofuscado). Asi que la condicion era <b>siempre falsa</b>, no se
     * marcaba ni una celda, y el tinte no hacia absolutamente NADA. Costo tres corridas de banco
     * mirando fotos: con el flag a on y a off las dos imagenes salian IDENTICAS al 0,00002 (el banco
     * es determinista: dos corridas con la misma config difieren un 0,01 % de luma).</p>
     *
     * <p><b>DE DONDE SALE EL COLOR</b>: de {@link BeaconBeamBlock#getColor()}, que es la interfaz que
     * el cristal tenido implementa precisamente para el haz del faro. Devuelve su {@link DyeColor} y
     * de ahi el {@code MapColor} real (azul = 0x334CB2, que deja pasar el 100 % del azul y el 29 % del
     * rojo).</p>
     *
     * <p><b>POR QUE UN INDICE Y NO EL COLOR</b>: el color no puede viajar en el {@code rgb} del
     * albedo. Para la GI, {@code albedo rgb == 0} significa AIRE ({@code field_gi.csh}: los bloques
     * intermedios de la difusion tienen que estar "vacios"), asi que darle color al vidrio lo volveria
     * OPACO para el rebote. El alfa, en cambio, ya era la marca de "subido": se parte en dos rangos -
     * 0 = sin subir, 255 = subido y neutro, <b>224 + ordinal = tine con ese color</b> (16 colores
     * caben en 240..239... o sea 224..239)- y el shader resuelve el color con una tabla de 16
     * constantes. Coste en el caso comun: una comparacion de alfa. (o_-)</p>
     */
    public static int indiceDeTinte(BlockState state) {
        if (state.is(net.minecraft.world.level.block.Blocks.TINTED_GLASS)) {
            return -1;                       // el vidrio tenido es OPACO en vanilla: no deja pasar luz
        }
        if (!(state.getBlock() instanceof net.minecraft.world.level.block.HalfTransparentBlock)) {
            return -1;                       // un cubo opaco no tine: la luz muere antes
        }
        if (!(state.getBlock() instanceof net.minecraft.world.level.block.BeaconBeamBlock haz)) {
            return -1;                       // vidrio normal, hielo, slime: sin color de tinte propio
        }
        net.minecraft.world.item.DyeColor color = haz.getColor();
        return color == null ? -1 : color.ordinal();
    }

    /** El viejo predicado, ahora como pregunta de si hay tinte (lo usan las puertas y la telemetria). */
    public static boolean tineLaLuz(BlockState state) {
        return indiceDeTinte(state) >= 0;
    }

    /**
     * [DELTA] (2026-11-14) EL VOLUMEN DE UNA FORMA, en fraccion del bloque (0..1).
     *
     * <p>Se suman las CAJAS (`toAabbs`), no la envolvente: la envolvente de una valla es casi un
     * cubo (el poste mas los travesanos llegan a las seis caras) y clasificarla por la envolvente la
     * volveria opaca, que es exactamente el error que se quiere evitar. (o_-)</p>
     */
    public static double volumenDeForma(VoxelShape forma) {
        if (forma == null || forma.isEmpty()) {
            return 0.0;
        }
        double total = 0.0;
        for (AABB caja : forma.toAabbs()) {
            double dx = Math.min(16.0, caja.maxX) - Math.max(0.0, caja.minX);
            double dy = Math.min(16.0, caja.maxY) - Math.max(0.0, caja.minY);
            double dz = Math.min(16.0, caja.maxZ) - Math.max(0.0, caja.minZ);
            if (dx > 0.0 && dy > 0.0 && dz > 0.0) {
                total += dx * dy * dz;
            }
        }
        return total / 4096.0;
    }

    /**
     * [DELTA] (2026-11-14) EL VOLUMEN A LOS CUATRO CODIGOS. Puro, para poder probarlo sin registro
     * de bloques (`VoxelOccupancyMediosTest`): en JUnit `BLOCK_STATE_REGISTRY` esta vacio (landmine
     * 46), asi que la parte que se prueba es esta y {@link #volumenDeForma}, no `Blocks.SNOW`. (o_-)
     *
     * <p>Los cortes: por debajo de 0,02 es ruido (una seta, un cable) y no atenua; hasta 0,375 es
     * FINO (capa de nieve de 1 a 3, alfombra, valla); hasta 0,80 es MEDIO (losa, escalera, nieve de
     * 4 a 6); por encima es OPACO (bloque entero o nieve de 7, que ya es una tapa). (⌒‿⌒)</p>
     */
    public static int codigoPorVolumen(double volumen) {
        if (volumen <= 0.02) {
            return NADA;
        }
        if (volumen < 0.375) {
            return FINO;
        }
        if (volumen < 0.80) {
            return MEDIO;
        }
        return OPACO;
    }

    /** Posicion de trabajo para pedir formas (una sola, no una por bloque: 4096 por seccion). (o_-) */
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();

    /** Cache estado -> codigo. La forma de oclusion de vanilla no depende de la posicion. (o_-) */
    private static final java.util.Map<BlockState, Integer> CODIGOS = new java.util.HashMap<>();

    /** Descarta la seccion mas lejana a la camara. */
    private static void evictFarthest() {
        // [DELTA] L1: se descarta la seccion MAS LEJANA a la camara, no la primera del mapa. La
        // version anterior descartaba la primera entrada, que con un mapa hash es esencialmente
        // arbitraria: la cache terminaba soltando lo que estaba al lado del jugador y guardando lo
        // del otro lado del mundo. El sesgo solo se nota con la cache llena, y por eso hay que hacerlo
        // bien y no "cuando se note".
        if (!hasViewer) {
            var it = SECTIONS.long2ObjectEntrySet().iterator();
            if (it.hasNext()) {
                it.next();
                it.remove();
                evictions++;
            }
            return;
        }
        long worstKey = 0L;
        double worstD2 = -1.0;
        // [DELTA] MEMORIA (2026-12-10): fastIterator REUSA la entrada en vez de crear un MapEntry
        // por elemento. Medido con JFR: este bucle alocaba 2,67 GB en 60 s (una entrada por cada
        // una de las 8.000 del mapa en CADA desalojo). El mapa es un Long2ObjectOpenHashMap
        // (linea 98), que SI implementa FastEntrySet: el cast esta garantizado por construccion. (o_-)
        @SuppressWarnings("unchecked")
        var it = ((Long2ObjectMap.FastEntrySet<long[]>) SECTIONS.long2ObjectEntrySet()).fastIterator();
        while (it.hasNext()) {
            Long2ObjectMap.Entry<long[]> entry = it.next();
            long k = entry.getLongKey();
            double dx = SectionPos.x(k) * 16 + 8 - viewerX;
            double dy = SectionPos.y(k) * 16 + 8 - viewerY;
            double dz = SectionPos.z(k) * 16 + 8 - viewerZ;
            double d2 = dx * dx + dy * dy + dz * dz;
            if (d2 > worstD2) {
                worstD2 = d2;
                worstKey = k;
            }
        }
        SECTIONS.remove(worstKey);
        evictions++;
    }

    /** Posicion del observador (para la eviccion por distancia). La fija el trabajo por frame. */
    public static void setViewer(double x, double y, double z) {
        viewerX = x;
        viewerY = y;
        viewerZ = z;
        hasViewer = true;
    }

    /** Invalida la seccion que contiene esa posicion (cambio de bloque). */
    public static void invalidate(int x, int y, int z) {
        SECTIONS.remove(cacheKeyOfBlock(x, y, z));
    }

    /**
     * La clave de la cache para una posicion de BLOQUE (la seccion que la contiene).
     * Visible para los tests (el contrato "bloque =&gt; seccion" tiene que ser EXACTO).
     */
    public static long cacheKeyOfBlock(int x, int y, int z) {
        return SectionPos.asLong(SectionPos.blockToSectionCoord(x),
                SectionPos.blockToSectionCoord(y), SectionPos.blockToSectionCoord(z));
    }

    /** La clave de la cache de una seccion (coordenadas de SECCION, sin conversion). */
    public static long cacheKeyOfSection(int sx, int sy, int sz) {
        return SectionPos.asLong(sx, sy, sz);
    }

    /**
     * [DELTA] P8 (2026-10-21): invalida la seccion DADA (coordenadas de SECCION, no de bloque).
     *
     * <p><b>EL BUG (la pista que dio el General el 2026-10-21)</b>: {@link #invalidate(int,int,int)}
     * espera coordenadas de BLOQUE (hace {@code blockToSectionCoord} por dentro), pero
     * {@code VoxelOccupancyBuffer.refreshSection} la llamaba con coordenadas de SECCION =&gt; se
     * invalidaba la seccion 16x16x16 BLOQUES mas alla de la real =&gt; <b>la cache real nunca se
     * invalidaba</b> =&gt; {@code copySection32} devolvia la grilla VIEJA =&gt; el bloque nuevo NUNCA
     * entraba en la grilla =&gt; <b>la luz lo atravesaba</b> (y la dinamica tambien, porque comparte
     * el mismo march). El terreno GENERADO si funcionaba: su cache se construyo bien y nunca se
     * toca. Ese era exactamente el reporte: "mapea las sombras del terreno generado, pero no las de
     * los bloques que coloco yo".</p>
     *
     * <p>Esta version toma la seccion tal cual =&gt; no hay conversion implicita que se pueda
     * equivocar.</p>
     */
    public static void invalidateSection(int sx, int sy, int sz) {
        SECTIONS.remove(cacheKeyOfSection(sx, sy, sz));
    }

    /** Invalida TODAS las secciones de un chunk (reemplazo de chunk completo). */
    public static void invalidateChunk(ChunkPos pos) {
        SECTIONS.long2ObjectEntrySet().removeIf(e ->
                SectionPos.x(e.getLongKey()) == pos.x && SectionPos.z(e.getLongKey()) == pos.z);
    }

    /** Vacia la cache (cambio de mundo / desconexion). */
    public static void clear() {
        SECTIONS.clear();
        CODIGOS.clear();
        solidBits = 0;
        queries = 0;
        builds = 0;
        evictions = 0;
    }

    public static int cachedSections() {
        return SECTIONS.size();
    }

    public static int solidBits() {
        return solidBits;
    }

    /** Linea de telemetria: es lo que se mira para saber si la grilla se LEYO. */
    public static String stats() {
        return "grilla: secciones=" + SECTIONS.size() + "/" + budget()
                + " builds=" + builds
                + " consultas=" + queries
                + " solidos=" + solidBits
                + " evicciones=" + evictions
                + " sinChunk=" + sinChunk
                + " fueraAltura=" + fueraAltura
                + " enabled=" + ENABLED;
    }

    /**
     * [DELTA] LUMINA PERF (2026-12-02): cuantas secciones se declararon VACIAS por estar fuera de la
     * altura del mundo (aire por definicion, sin reintento). Es el numero que dice cuanto churn se
     * quito el corte del 02-12. (o_-)
     */
    public static long fueraAltura() {
        return fueraAltura;
    }

    /** Las peticiones de rejilla que fallaron por el chunk (esas SI pueden contestar manana). (o_-) */
    public static long sinChunk() {
        return sinChunk;
    }

    /** [DELTA] (2026-11-30): las lecturas del MUNDO que pago el barrido (cache miss). (x_x) */
    public static long builds() {
        return builds;
    }

    /** [DELTA] (2026-11-30): las secciones que se tiraron para hacer sitio. (x_x) */
    public static long evictions() {
        return evictions;
    }

    /** [DELTA] (2026-11-30): el tope EFECTIVO (para la linea de telemetria del campo). (o_-) */
    public static int budgetEfectivo() {
        return budget();
    }
}
