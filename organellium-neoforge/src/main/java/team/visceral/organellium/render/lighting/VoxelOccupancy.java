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

import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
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

    /** 16^3 bits / 64 bits por long. */
    public static final int LONGS_PER_SECTION = 64;
    /** 64 longs x 8 bytes. */
    public static final int BYTES_PER_SECTION = LONGS_PER_SECTION * 8;

    private static final int SIDE = 16;
    private static final int SIDE_MASK = SIDE - 1;

    /** Seccion vacia compartida: ⊘se asigna un arreglo por seccion de aire. */
    private static final long[] EMPTY = new long[LONGS_PER_SECTION];

    private static final Long2ObjectMap<long[]> SECTIONS = new Long2ObjectOpenHashMap<>();

    /**
     * Tope de secciones cacheadas. 8192 secciones x 512 B = 4 MB: el radio de luz maximo (512 bloques
     * de lado) NO entra entero, pero el presupuesto de luz no lo necesita (la luz puntual es local).
     * La eviccion es por DISTANCIA a la camara, ⊘por orden de insercion: lo lejano es lo que sobra.
     */
    private static final int BUDGET =
            Integer.getInteger("organellium.light.occupancy.budget", 8192);

    /** Kill-switch (patron del proyecto: prefijo `?` = default TRUE, `-D...=false` lo apaga). */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.occupancy", "true"));

    // --- telemetria: lo que permite decir "esto se leyo" en vez de "esto compila" ---
    private static long queries;
    private static long builds;
    private static long evictions;
    private static int solidBits;

    /** Observador para la eviccion por distancia. Lo fija el trabajo por frame. */
    private static double viewerX;
    private static double viewerY;
    private static double viewerZ;
    private static boolean hasViewer;

    private VoxelOccupancy() {
    }

    /**
     * @return {@code true} si el bloque en esa posicion de MUNDO ocluye luz.
     */
    public static boolean isSolid(LevelReader level, int x, int y, int z) {
        if (!ENABLED) {
            return false;
        }
        queries++;
        long[] section = section(level, SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        if (section == null || section == EMPTY) {
            return false;
        }
        int idx = ((y & SIDE_MASK) << 8) | ((z & SIDE_MASK) << 4) | (x & SIDE_MASK);
        return (section[idx >>> 6] & (1L << (idx & 63))) != 0L;
    }

    /** uint32 por seccion: 4096 bits / 32. El shader lee `uint`, ⊘`uint64`. */
    public static final int WORDS32_PER_SECTION = 128;

    /**
     * Copia una seccion como WORDS DE 32 BITS (lo que lee el shader).
     *
     * <p>Por que ⊘se manda el {@code long[]} directo: GLSL **⊘tiene uint de 64 bits en core**; mandar
     * longs obligaria a la extension de aritmetica de 64 bits a cambio de nada. El par
     * {@code (int) w} / {@code (int)(w >>> 32)} es la vista little-endian del long, que es lo que un
     * arreglo de {@code uint} ve del otro lado.
     *
     * @return {@code false} si la seccion ⊘esta disponible (chunk ⊘cargado)
     */
    public static boolean copySection32(LevelReader level, int sx, int sy, int sz, int[] out) {
        long[] sec = section(level, sx, sy, sz);
        if (sec == null) {
            return false;
        }
        for (int i = 0; i < LONGS_PER_SECTION; i++) {
            long w = sec[i];
            out[i * 2] = (int) w;
            out[i * 2 + 1] = (int) (w >>> 32);
        }
        return true;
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
        if (SECTIONS.size() >= BUDGET) {
            evictFarthest();
        }
        SECTIONS.put(key, built);
        builds++;
        if (built != EMPTY) {
            for (long w : built) {
                solidBits += Long.bitCount(w);
            }
        }
        return built;
    }

    /** Construye el bitmask leyendo el chunk del nivel. Devuelve {@link #EMPTY} si la seccion es aire. */
    private static long[] build(LevelReader level, int sx, int sy, int sz) {
        // [DELTA] LUMINA (2026-10-21): LAS SOMBRAS DE BLOQUES OFF = la grilla de solidez va VACIA
        // => `solidRel` (el include compartido) no encuentra nada solido => NINGUN compute ocluye
        // (ni el near tier, ni el far tier, ni el rebote, ni el splat dinamico) => la luz atraviesa
        // los muros (luz plana).
        //
        // POR QUE ESTE PUNTO Y NO OTRO: la grilla de solidez es la UNICA fuente de oclusion de todo
        // el motor (los 5 computes leen el MISMO include, `organellium_occlusion.glsl`) => vaciarla
        // aqui apaga las sombras de bloques de una vez, sin tocar ningun shader y sin desincronizar
        // el espejo de CPU (`VoxelOcclusion.occluded`, que usa ESTA MISMA cache) => la sonda de
        // paridad sigue viendo lo mismo que la GPU.
        if (!team.visceral.organellium.glue.config.LuminaConfig.blockShadowsEnabled()) {
            return EMPTY;
        }
        ChunkAccess access = level.getChunk(sx, sz, ChunkStatus.FULL, false);
        if (!(access instanceof LevelChunk chunk)) {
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
        long[] out = new long[LONGS_PER_SECTION];
        boolean any = false;
        for (int y = 0; y < SIDE; y++) {
            for (int z = 0; z < SIDE; z++) {
                for (int x = 0; x < SIDE; x++) {
                    BlockState state = sec.getBlockState(x, y, z);
                    // `canOcclude` es el mismo predicado que usa la propagacion de luz de vanilla para
                    // "esto tapa": una losa, una escalera o una hoja NO ocultan la cara completa.
                    if (state.canOcclude()) {
                        int idx = (y << 8) | (z << 4) | x;
                        out[idx >>> 6] |= 1L << (idx & 63);
                        any = true;
                    }
                }
            }
        }
        return any ? out : EMPTY;
    }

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
        for (Long2ObjectMap.Entry<long[]> entry : SECTIONS.long2ObjectEntrySet()) {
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
        return "grilla: secciones=" + SECTIONS.size() + "/" + BUDGET
                + " builds=" + builds
                + " consultas=" + queries
                + " solidos=" + solidBits
                + " evicciones=" + evictions
                + " enabled=" + ENABLED;
    }
}
