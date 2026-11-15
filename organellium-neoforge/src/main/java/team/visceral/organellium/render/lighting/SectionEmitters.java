// [DELTA] C1c (2026-10-19): LOS EMISORES REALES de cada seccion -- la ENTRADA del horneado.
// Ver docs/plans/luz-vigente.md (Batch 1, C1c).
//
// QUE ES: para cada seccion de la caja, la lista de bloques que EMITEN (posicion, nivel y color). Es
// lo que reemplaza al emisor sintetico de C1: el campo pasa de "una antorcha en el centro de una caja"
// a "las antorchas que el jugador realmente puso".
//
// EL COLOR SALE DE EmitterColor (promedio de los pixeles de la textura del bloque), que ya existia para
// el termino por fragmento. Es el MISMO dato usado mejor: ahi era un tinte, aca es la entrada fisica del
// horneado. Y por eso es compatible con mods POR CONSTRUCCION: no hay tabla de colores que mantener.
//
// POR QUE SE EMPAQUETA EN uint Y NO EN BYTES SUELTOS: el shader lo lee como `uint[]` (std430). Dos
// uint por emisor alcanzan:
//   u0 = x | (y << 4) | (z << 8) | (nivel << 12)     (x,y,z en 0..15 => 4 bits cada uno)
//   u1 = r | (g << 8) | (b << 16)                    (los 3 canales del color)
//
// POR QUE HAY TOPE POR SECCION: el bucle del shader tiene que tener un fin COMPILABLE, y una lista sin
// tope obliga a leerla entera. Con 8 alcanza y sobra (una seccion de 16^3 bloques con mas de 8 emisores
// es una granja de lamparas, y ahi lo que importa es que HAY luz, no cual de las 20 la puso).
//
// COSTO: 4096 lecturas de bloque por seccion, repartidas como la grilla (pocos slots por frame). El
// mundo no cambia mas rapido que eso.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;
import team.visceral.organellium.render.chunk.EmitterColor;

public final class SectionEmitters {

    /**
     * [DELTA] P4-fix (2026-10-20): TOPE POR SECCION = 32 (era 8).
     *
     * <p>POR QUE 8 ERA UN BUG (y no una optimizacion): con el tope en 8, una seccion que ya tenia 8
     * emisores NO ADMITIA mas => una antorcha nueva en esa seccion nunca entraba en la lista => su luz
     * no existia (el reporte del General: "la luz colocada no se ve en absoluto, la de mi mano si" =>
     * la que ya estaba puesta era de las 8 primeras; la nueva, la octava nona, no existia). Lo mismo
     * explicaba la lava "a medias": era el noveno emisor de su seccion.
     *
     * <p>El costo: el bucle del horneado recorre los emisores de las 27 secciones vecinas (la prueba de
     * distancia es barata; el march solo corre para los que estan en alcance) => 32 en vez de 8 sube
     * el trabajo del horneado en las zonas con muchas luces, y 256 secciones x 65 uints = 66 KB de
     * buffer (antes 17 KB). El tope sigue existiendo (el shader tiene que ser finito).
     */
    public static final int MAX_PER_SECTION = 32;

    /**
     * [DELTA] (2026-11-15) LAS CELDAS DE 4^3 DE UNA SECCION (64): el barrido guarda UN emisor por celda
     * (el de mas emision) y de ahi salen los {@link #MAX_PER_SECTION} mejores. Ver el porque en el
     * bucle de `collect`.
     */
    private static final int BUCKETS = 64;
    private static final int[] BUCKET_P0 = new int[BUCKETS];
    private static final int[] BUCKET_P1 = new int[BUCKETS];

    /**
     * [DELTA] (2026-11-15) EL MODELO DE VOLUMEN: una seccion con mas de {@link #DENSOS} bloques
     * emisores es un MEDIO (lago de lava, bosque de glow berries), no un punado de antorchas. Se
     * colapsa a los OCHO octantes de 8^3 y el horneado pasa de 32 fuentes a 8 por seccion: **4x menos**
     * trabajo en el caso que mas costaba, y el aspecto no cambia porque el medio es uniforme.
     */
    public static final int DENSOS = Math.max(32, Integer.getInteger("organellium.light.field.densos", 96));
    private static final int MACRO_CELDAS = 8;
    private static final int[] MACRO_P0 = new int[MACRO_CELDAS];
    private static final int[] MACRO_P1 = new int[MACRO_CELDAS];

    /** 1 (count) + 2 (u0,u1) x MAX. El shader hardcodea este 17: los dos lados o ninguno. */
    public static final int UINTS_PER_SECTION = 1 + 2 * MAX_PER_SECTION;

    public static final int SECTIONS = VoxelOccupancyBuffer.SLOTS;
    public static final int BYTES = SECTIONS * UINTS_PER_SECTION * Integer.BYTES;

    private static StorageBuffer buffer;

    private static final ByteBuffer STAGING =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    /** [DELTA] P6 (2026-10-20): la posicion mutable REUSADA se fue con el barrido rapido (el bloque se
     * lee del `LevelChunkSection`, que ya sabe sus coordenadas locales). */

    private static long collected;
    private static long sectionsWithEmitters;
    private static long missingSections;
    private static boolean traced;

    /** Cursor del refresco incremental + ultimo origen visto (si cambia, el mapeo slot->seccion es viejo). */
    private static int cursor;
    /**
     * [DELTA] P6 (2026-10-20): EL SELLO DE CADA SECCION EN SU SLOT DEL ANILLO.
     *
     * <p>QUE ES: para cada slot del anillo, que seccion de MUNDO tiene AHORA los datos. Con el anillo
     * (el "scroll" del atlas), las secciones que SIGUEN dentro de la caja conservan sus datos cuando
     * la caja se mueve (no hay que releerlas: eso es lo que hace el anillo barato) y las que ENTRAN
     * reciben el slot de la que SALE (datos VIEJOS de otra seccion).
     *
     * <p>POR QUE HACE FALTA (el bug que dejo el near tier MUERTO): antes, cuando la caja se movia,
     * el barrido VOLVIA A EMPEZAR POR EL PRINCIPIO (cursor = 0). El barrido son 256 secciones y el
     * presupuesto son 4 por frame: si la caja se mueve cada pocos segundos, el barrido NUNCA
     * terminaba =&gt; los emisores de las secciones nuevas no llegaban NUNCA al compute =&gt; el campo
     * de irradiancia quedaba NEGRO (sin luz de bloques, sin sombras y sin color: exactamente lo que
     * reporto el General). Con el sello, el barrido NO se reinicia: primero refresca las secciones
     * VIEJAS (las que entraron) y despues sigue con el resto.
     */
    private static final long[] slotStamp = new long[SECTIONS];
    /** Cursor de la busqueda de secciones viejas (recorre las 256 posiciones de la caja). */
    private static int staleCursor;

    /**
     * [DELTA] P6 (2026-10-20): Empaqueta una seccion de mundo en 63 bits (21 por eje).
     *
     * <p>POR QUE SIN SIGNO: los negativos tambien tienen que tener sello propio (con el signo, el
     * bit alto se contaminaria entre ejes y dos secciones distintas podrian dar el mismo sello).
     */
    public static long sectionStamp(int sx, int sy, int sz) {
        return ((long) (sx & 0x1FFFFF) << 42) | ((long) (sy & 0x1FFFFF) << 21) | (sz & 0x1FFFFF);
    }

    private static int lastOriginSx = Integer.MIN_VALUE;
    private static int lastOriginSy;
    private static int lastOriginSz;
    private static long uploads;
    private static long emittersTotal;
    private static boolean tracedFirst;
    /** [DELTA] 2026-10-19 (noche): la traza de todos los slots (ver `traceEmittersOnce`). */
    private static boolean tracedAll;
    /** [DELTA] 2026-10-19 (noche): el ultimo resumen impreso (para no inundar el log). */
    private static long ultimoResumen = Long.MIN_VALUE;

    private SectionEmitters() {
    }

    /**
     * Recolecta los emisores de UNA seccion de la caja y los deja en el staging.
     *
     * <p>El orden de recorrido es y -> z -> x para que coincida con el empaquetado de bits de
     * {@link VoxelOccupancy} ({@code idx = (y << 8) | (z << 4) | x}): no hace falta que coincida para
     * que funcione, pero si para poder leer las dos cosas en paralelo cuando algo no cierra.
     *
     * <p>[DELTA] F0 (2026-10-19): {@code sx, sy, sz} son la seccion de MUNDO (el recorrido sigue
     * siendo sobre las secciones de la caja) y el dato se escribe en el slot del ANILLO de esa seccion
     * ({@link VoxelOccupancyBuffer#ringSlot}). Antes se escribia en el slot de la posicion en la caja:
     * al mover la caja, todas las secciones cambiaban de slot y habia que re-hornear las 256.
     */
    public static void writeSlot(LevelReader level, int slot, int sx, int sy, int sz) {
        int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
        int base = rslot * UINTS_PER_SECTION;
        int count = 0;
        boolean changed = false;
        if (level != null) {
            // [DELTA] P6 (2026-10-20): EL BARRIDO USA EL CAMINO RAPIDO (el chunk UNA vez por seccion).
            //
            // ANTES: `level.getBlockState(POS)` por bloque => 4096 busquedas de chunk POR SECCION (la
            // busqueda de chunk es la parte cara: un hash + una comprobacion de limites por bloque).
            // Con 4 secciones por frame eso son 16.384 busquedas de chunk por frame => el "lag
            // tremendo" que reporto el General, y (PEOR) el juego a 20 fps => el barrido de 256
            // secciones (64 frames) NUNCA terminaba => los emisores no llegaban nunca al compute =>
            // el near tier entero en negro.
            //
            // AHORA: el chunk se pide UNA vez por seccion y los bloques se leen del `LevelChunkSection`
            // (la paleta) => el mismo trabajo que hace `VoxelOccupancy.build` (que ya era rapido).
            ChunkAccess access = level.getChunk(sx, sz, ChunkStatus.FULL, false);
            LevelChunkSection section = null;
            if (access instanceof LevelChunk chunk) {
                int index = level.getSectionIndexFromSectionY(sy);
                if (index >= 0 && index < chunk.getSectionsCount()) {
                    section = chunk.getSection(index);
                }
            }
            if (section == null) {
                // Sin chunk (no cargado) o sin seccion: no hay emisores. Se escribe una lista VACIA
                // (no se deja la anterior: un bloque fantasma de otra seccion).
                //
                // [DELTA] P6 (2026-10-20): Y SE PONE EN LA COLA DE REINTENTO. El sello se pone igual
                // (si no, el barrido se quedaria atascado reintentando una seccion sin chunk y las
                // demas no se leerian nunca), pero la seccion se vuelve a intentar cuando el chunk
                // llegue: sin esto, una seccion vista antes de que cargara su chunk se quedaba NEGRA
                // hasta que la caja se moviera.
                if (STAGING_I.get(base) != 0) {
                    changed = true;
                }
                STAGING_I.put(base, 0);
                slotStamp[rslot] = sectionStamp(sx, sy, sz);
                pushRetry(sx, sy, sz);
                writtenSinceReset++;
                collected++;
                return;
            }
            int bx0 = sx * 16;
            int by0 = sy * 16;
            int bz0 = sz * 16;
            // [DELTA] (2026-11-15) EL TOPE YA NO ES "LOS PRIMEROS 32 EN ORDEN DE BARRIDO".
            //
            // EL BUG (reportado por el General: "en lagos de lava a partir de cierta altura no se
            // iluminan correctamente, y un bloque de luz que pongas tampoco"): los tres bucles cortaban
            // en `count < MAX_PER_SECTION` recorriendo y,z,x => una seccion LLENA de lava (un lago)
            // gastaba el tope en los primeros bloques de la esquina INFERIOR y el resto de la seccion
            // no existia como emisor (escalones duros en la piedra de al lado) y, peor, un glowstone
            // colocado en esa seccion NO entraba en la lista porque ya estaba llena.
            //
            // LA FORMA: se recorre la seccion ENTERA (es el coste normal del barrido: 16.384 lecturas
            // por frame) y se guarda UN emisor por CELDA DE 4^3 (64 celdas), quedandose con el de mas
            // emision. Despues se eligen los MAX_PER_SECTION mejores: el volumen queda repartido en vez
            // de amontonado en un rincon, y un bloque de luz nuevo gana su celda.
            java.util.Arrays.fill(BUCKET_P0, 0);
            // [DELTA] (2026-11-15) cuantos bloques emisores HAY (no cuantos caben): es lo que decide si
            // la seccion es un MEDIO (ver `DENSOS` y el modelo de volumen mas abajo).
            int emitTotal = 0;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState state = section.getBlockState(x, y, z);
                        int emission = state.getLightEmission();
                        // [DELTA] LUMINA (2026-10-21): LAS REGLAS DE LORE.
                        //
                        // Hay bloques que DEBERIAN iluminar y vanilla no les da luz porque su estado no
                        // cambia (o no tiene "estado encendido"): el polvo de redstone ENCENDIDO, el
                        // cubo de magma ENCENDIDO, el cristal del End y el torchflower. El General los
                        // pidio por lore (2026-10-21).
                        //
                        // EL CHEQUEO BARATO: `isCandidate` son 4 comparaciones de bloque, y el caso
                        // comun es que el bloque no sea ninguno => no se paga ni el `getBlockState` del
                        // bloque de abajo (que SI es caro: sale de la seccion).
                        float[] loreColor = null;
                        if (emission <= 0 && LoreEmitters.isCandidate(state)) {
                            // OJO: a `belowOf` se le pasan las RELATIVAS a la seccion (x, y, z) y las
                            // ABSOLUTAS (bx0+x, ...): `LevelChunkSection.getBlockState` pide las
                            // relativas (con las absolutas reventaba el paletado: crash medido el
                            // 2026-10-21 al encender el redstone).
                            int loreLevel = LoreEmitters.level(state, level,
                                    LoreEmitters.belowOf(section, level, x, y, z,
                                            bx0 + x, by0 + y, bz0 + z));
                            if (loreLevel > 0) {
                                emission = loreLevel;
                                loreColor = LoreEmitters.color(state);
                            }
                        }
                        if (emission <= 0) {
                            continue;
                        }
                        // [DELTA] P7 (2026-10-20): EL COLOR CON TINTE (ver `EmitterColor.of`).
                        //
                        // POR QUE: hay bloques cuyo color NO esta en la textura (lo pone el codigo del
                        // mod o el bioma). El caso que reporto el General: el Hanging Prismarite de
                        // Regions Unexplored (sprite BLANCO, color por posicion) => nuestra luz salia
                        // BLANCA. `BlockColors.getColor` es la misma via que el render de vanilla =>
                        // el color es el que se ve en el mundo, y cambia con la posicion.
                        float[] c = loreColor != null
                                ? loreColor
                                : EmitterColor.of(state, level, bx0 + x, by0 + y, bz0 + z);
                        int r = clamp255(Math.round(c[0] * 255.0f));
                        int g = clamp255(Math.round(c[1] * 255.0f));
                        int b = clamp255(Math.round(c[2] * 255.0f));
                        int p0 = x | (y << 4) | (z << 8) | (emission << 12);
                        int p1 = r | (g << 8) | (b << 16);
                        emitTotal++;
                        // [DELTA] C3 (2026-10-19): DETECCION DE CAMBIO. Es lo que hace que el horneado
                        // sea "por cambio" y no "por frame". Se compara ANTES de escribir: el staging ES
                        // el estado anterior, asi que la comparacion es gratis (dos lecturas de int).
                        // POR QUE ACA Y NO EN UN MIXIN DE setBlock: este barrido YA lee todos los
                        // bloques de la seccion (no agrega ni una lectura) y cubre TODAS las causas de
                        // cambio (colocacion, ruptura, explosion, piston, crecimiento), no solo las que
                        // pasan por una funcion concreta.
                        // [DELTA] (2026-11-15) A LA CELDA DE 4^3, no directo a la lista.
                        int bucket = (x >> 2) | ((y >> 2) << 2) | ((z >> 2) << 4);
                        if (BUCKET_P0[bucket] != 0 && (BUCKET_P0[bucket] >>> 12) >= emission) {
                            continue;       // su celda ya tiene un emisor igual o mas fuerte
                        }
                        BUCKET_P0[bucket] = p0;
                        BUCKET_P1[bucket] = p1;
                    }
                }
            }
            // [DELTA] (2026-11-15) EL MODELO DE VOLUMEN: UNA SECCION DENSA NO SON 32 ANTORCHAS.
            //
            // Un lago de lava o un bosque de glow berries tienen CIENTOS de emisores en una seccion. Con
            // 32 por seccion el horneado cuesta 27 secciones x 32 = 864 emisores x 4.096 muestras = 3,5
            // millones de pares por seccion horneada, y el reparto ademas sale amontonado.
            //
            // LA LEY: si la seccion es DENSA (mas de `DENSOS` bloques emisores) su luz es la de un
            // VOLUMEN, no la de puntos sueltos. Se colapsa a OCHO celdas de 8^3 (una por octante, la de
            // mas emision de cada una): el lago entero queda representado, el coste por horneado baja
            // 4x y el aspecto no cambia porque un lago es uniforme por definicion.
            //
            // LO QUE NO ES: no es una integral del volumen (no reparte la energia de N bloques entre la
            // celda). Es "la fuente mas fuerte del octante representa al octante", que para un medio
            // continuo es exactamente lo que se ve.
            int max = MAX_PER_SECTION;
            int[] src0 = BUCKET_P0;
            int[] src1 = BUCKET_P1;
            int celdas = BUCKETS;
            if (emitTotal > DENSOS) {
                java.util.Arrays.fill(MACRO_P0, 0);
                for (int b = 0; b < BUCKETS; b++) {
                    if (BUCKET_P0[b] == 0) {
                        continue;
                    }
                    // de la celda de 4^3 (x>>2 | y>>2<<2 | z>>2<<4) a la de 8^3 (un octante)
                    int m = ((b & 3) >> 1)
                            | ((((b >> 2) & 3) >> 1) << 1)
                            | ((((b >> 4) & 3) >> 1) << 2);
                    if (MACRO_P0[m] == 0 || (MACRO_P0[m] >>> 12) < (BUCKET_P0[b] >>> 12)) {
                        MACRO_P0[m] = BUCKET_P0[b];
                        MACRO_P1[m] = BUCKET_P1[b];
                    }
                }
                src0 = MACRO_P0;
                src1 = MACRO_P1;
                celdas = MACRO_CELDAS;
                max = MACRO_CELDAS;
            }
            // Los mejores de las celdas (seleccion trivial: como mucho 32 x 64 comparaciones).
            for (int n = 0; n < max; n++) {
                int mejor = -1;
                int mejorE = -1;
                for (int b = 0; b < celdas; b++) {
                    int e = src0[b] >>> 12;
                    if (src0[b] != 0 && e > mejorE) {
                        mejorE = e;
                        mejor = b;
                    }
                }
                if (mejor < 0) {
                    break;
                }
                int p0 = src0[mejor];
                int p1 = src1[mejor];
                src0[mejor] = 0;
                if (STAGING_I.get(base + 1 + count * 2) != p0
                        || STAGING_I.get(base + 2 + count * 2) != p1) {
                    changed = true;
                }
                STAGING_I.put(base + 1 + count * 2, p0);
                STAGING_I.put(base + 2 + count * 2, p1);
                count++;
            }
        } else {
            missingSections++;
        }
        if (STAGING_I.get(base) != count) {
            changed = true;
        }
        STAGING_I.put(base, count);
        // [DELTA] P6 (2026-10-20): EL SELLO. A partir de aqui, este slot tiene los datos de ESTA
        // seccion de mundo => el barrido ya no lo tiene que refrescar (hasta que la caja se mueva y
        // otra seccion le robe el slot).
        slotStamp[rslot] = sectionStamp(sx, sy, sz);
        if (changed) {
            OrganelliumField.markDirtyAroundWorld(sx, sy, sz);
        }
        writtenSinceReset++;
        if (count > 0) {
            sectionsWithEmitters++;
            emittersTotal += count;
        }
        collected++;
    }

    /**
     * [DELTA] P6 (2026-10-20): LA COLA DE REINTENTO (las secciones cuyo chunk todavia no estaba
     * cargado cuando se leyeron).
     *
     * <p>Son pocas (el juego ya tiene cargados los chunks alrededor del jugador) y el reintento es
     * de a dos por frame: si el chunk llega, la seccion se relee y su luz aparece; si no, se queda
     * en la cola (con un tope, para que no crezca sin fin).
     */
    private static final int RETRY_MAX = 128;
    private static final int[] RETRY = new int[RETRY_MAX * 3];
    private static int retryCount;
    private static int retryCursor;

    private static void pushRetry(int sx, int sy, int sz) {
        if (retryCount >= RETRY_MAX) {
            // La cola esta llena: se descarta la mas vieja (la mas lejana, casi seguro).
            System.arraycopy(RETRY, 3, RETRY, 0, (RETRY_MAX - 1) * 3);
            retryCount = RETRY_MAX - 1;
        }
        RETRY[retryCount * 3] = sx;
        RETRY[retryCount * 3 + 1] = sy;
        RETRY[retryCount * 3 + 2] = sz;
        retryCount++;
    }

    /** Reintenta un par de secciones de la cola (las que no se pudieron leer). */
    private static void retryPending(LevelReader level) {
        if (retryCount <= 0) {
            return;
        }
        int n = Math.min(2, retryCount);
        for (int i = 0; i < n; i++) {
            int idx = (retryCursor + i) % retryCount;
            int sx = RETRY[idx * 3];
            int sy = RETRY[idx * 3 + 1];
            int sz = RETRY[idx * 3 + 2];
            // Si la seccion ya no esta en la caja, su dato no importa (lo releera el barrido).
            int ox = VoxelOccupancyBuffer.originSx();
            int oy = VoxelOccupancyBuffer.originSy();
            int oz = VoxelOccupancyBuffer.originSz();
            if (ox == Integer.MIN_VALUE) {
                return;
            }
            if (sx < ox || sx >= ox + VoxelOccupancyBuffer.BOX_X
                    || sy < oy || sy >= oy + VoxelOccupancyBuffer.BOX_Y
                    || sz < oz || sz >= oz + VoxelOccupancyBuffer.BOX_Z) {
                continue;
            }
            ChunkAccess access = level.getChunk(sx, sz, ChunkStatus.FULL, false);
            if (!(access instanceof LevelChunk chunk)) {
                continue;
            }
            int index = level.getSectionIndexFromSectionY(sy);
            if (index < 0 || index >= chunk.getSectionsCount() || chunk.getSection(index) == null) {
                continue;
            }
            // El chunk YA esta: se relee (writeSlot vuelve a escribir los emisores y marca el cambio).
            writeSlot(level, -1, sx, sy, sz);
            // Y sale de la cola de reintento.
            removeRetry(idx);
        }
        retryCursor = (retryCursor + n) % Math.max(1, retryCount);
    }

    private static void removeRetry(int idx) {
        int last = retryCount - 1;
        if (idx != last) {
            System.arraycopy(RETRY, (idx + 1) * 3, RETRY, idx * 3, (last - idx) * 3);
        }
        retryCount = last;
        if (retryCursor > retryCount) {
            retryCursor = 0;
        }
    }

    /** El trabajo por frame: recolecta unos slots (round-robin) y sube el buffer. */
    public static void tick(LevelReader level, int originSx, int originSy, int originSz,
                            VkCommandBuffer cb, int slotsPerFrame) {
        traceOnce();
        // La caja se MUEVE con el jugador: si el origen cambio, el mapeo slot -> seccion quedo viejo y
        // hay que rehacerlo. Se reinicia el cursor (amortizado: la caja entera tarda ~1 s a 60 fps) en
        // vez de rehacerla de golpe, que serian 256 x 4096 lecturas de bloque en un frame.
        if (originSx != lastOriginSx || originSy != lastOriginSy || originSz != lastOriginSz) {
            lastOriginSx = originSx;
            lastOriginSy = originSy;
            lastOriginSz = originSz;
            // [DELTA] P6 (2026-10-20): EL BARRIDO NO SE REINICIA.
            //
            // ANTES: `cursor = 0` => el barrido entero (256 secciones, 4 por frame = 64 frames)
            // volvia a empezar con cada movimiento de la caja. Con la caja moviendose cada 3-10 s y
            // el juego a 20-30 fps, el barrido NUNCA terminaba => los emisores de las secciones nuevas
            // NO LLEGABAN NUNCA al compute => el campo de irradiancia quedaba NEGRO: sin luz de
            // bloques, sin sombras de bloques y sin color. Era el near tier entero, muerto.
            //
            // AHORA: el cursor sigue (las secciones que siguen dentro conservan sus emisores: para eso
            // es el anillo) y las secciones VIEJAS (las que entraron en la caja) se refrescan PRIMERO
            // (ver `nextStaleSlot`), que es lo que hace falta para que la luz exista.
            staleCursor = 0;
            // [DELTA] P7-fix (2026-10-20): LA RAFAJA DE EMISORES (la capa que entra, ENTERA).
            //
            // POR QUE: la seccion que ENTRA en la caja necesita SUS emisores ANTES de que se
            // hornee (si no, se hornea con los de la seccion que salio => su luz sale de otro sitio o
            // sale NEGRA). Y el horneado de esa capa es una RAFAJA (un solo frame, ver
            // `OrganelliumField.bake`) => los emisores tienen que estar listas ANTES, en el mismo
            // frame. El orden del frame lo garantiza: `VulkanDynLightFeed` llama a este tick ANTES
            // que `OrganelliumField.tick`.
            //
            // EL COSTO: 64-128 secciones x 4096 bloques (la paleta) = ~500.000 lecturas en un frame.
            // Es un pico de CPU de unos pocos ms, UNA vez por movimiento de caja.
            refreshStaleNow(level, originSx, originSy, originSz);
        }
        int n = Math.max(1, Math.min(slotsPerFrame, SECTIONS));
        int done = 0;
        // (1) LAS VIEJAS PRIMERO: las secciones que ENTRARON en la caja (su slot del anillo tiene los
        // datos de la seccion que salio). Sin esto, su luz seria la de otro sitio (la "filtracion").
        //
        // EL PRESUPUESTO DOBLE (y el barrido de seguridad en pausa): durante la recuperacion hay que
        // catchar hasta 192 secciones (las que entran cuando la caja se mueve 2 secciones) y con 4 por
        // frame serian 48 frames (~0,8 s de luz faltante en el borde de la caja). Con 8 por frame son
        // 24 frames. En el regimen normal (nada viejo) el trabajo es el de siempre: 4 por frame.
        //
        // [DELTA] P7-fix (2026-10-20): EL PRESUPUESTO SE ADAPTA A CUANTAS HAY. Con el arreglo del
        // movimiento de caja (solo se re-hornEAN las secciones que ENTRAN) el numero de viejas es
        // el de la capa que entra (64 en un movimiento vertical) => con 8 por frame tardaban 8 frames
        // en tener sus emisores => el horneado de esa capa usaba los emisores de la seccion que
        // habia salido (luz filtrada) durante esos frames. Con el presupuesto adaptable (16) son 4.
        int stale = countStale(originSx, originSy, originSz);
        int staleBudget = Math.max(n * 2, Math.min(16, stale));
        while (done < staleBudget) {
            int pos = nextStaleSlot(originSx, originSy, originSz);
            if (pos < 0) {
                break;
            }
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            writeSlot(level, pos, originSx + x, originSy + y, originSz + z);
            done++;
        }
        // (2) El barrido de seguridad: los cambios del mundo que NO pasan por un evento (explosiones,
        // pistones, fluidos). Es el round-robin de siempre (y NO corre mientras hay secciones viejas:
        // esas tienen prioridad, su luz es la que falta).
        while (done < n) {
            int slot = cursor;
            cursor = (cursor + 1) % SECTIONS;
            int x = slot % VoxelOccupancyBuffer.BOX_X;
            int rest = slot / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            writeSlot(level, slot, originSx + x, originSy + y, originSz + z);
            done++;
        }
        if (cb != null) {
            buffer().reset();
            buffer().recordCopyCmd(staging());
            uploads++;
        }
        // [DELTA] P6 (2026-10-20): los reintentos de las secciones cuyo chunk no estaba cargado.
        retryPending(level);
    }

    /**
     * [DELTA] P7-fix (2026-10-20): REFRESCA AHORA TODAS LAS SECCIONES VIEJAS DE LA CAJA.
     *
     * <p>Se llama en el frame en que la caja se mueve: las secciones que ENTRAN necesitan sus
     * emisores antes de que se horneen (la rafaja de horneado es de un solo frame).
     */
    private static void refreshStaleNow(LevelReader level, int ox, int oy, int oz) {
        for (int pos = 0; pos < SECTIONS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] == sectionStamp(sx, sy, sz)) {
                continue;                   // ya esta al dia (su slot tiene sus datos)
            }
            writeSlot(level, pos, sx, sy, sz);
        }
    }

    /**
     * [DELTA] P7-fix (2026-10-20): CUANTAS SECCIONES DE LA CAJA TIENEN EN SU SLOT LOS DATOS DE OTRA
     * seccion (las "viejas": las que entraron y todavia no se refrescaron).
     *
     * <p>Es un recorrido de 256 comparaciones (gratis) y sirve para ajustar el presupuesto del
     * refresco: si hay muchas, hay que refrescarlas mas rapido (su luz es la de otro sitio hasta
     * que se refrescan).
     */
    private static int countStale(int ox, int oy, int oz) {
        int n = 0;
        for (int pos = 0; pos < SECTIONS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] != sectionStamp(sx, sy, sz)) {
                n++;
            }
        }
        return n;
    }

    /**
     * [DELTA] P6 (2026-10-20): LA SIGUIENTE SECCION VIEJA de la caja.
     *
     * <p>Devuelve la POSICION dentro de la caja (-1 si no hay ninguna). "Vieja" = su slot del anillo
     * tiene los datos de otra seccion de mundo (la que salio de la caja).
     *
     * <p>POR QUE UN CURSOR Y NO UN BARRIDO COMPLETO: recorrer las 256 posiciones por frame es
     * barato (256 comparaciones) y el cursor hace que el caso normal (nada viejo) cueste 256
     * comparaciones, no 256 lecturas de seccion.
     */
    private static int nextStaleSlot(int ox, int oy, int oz) {
        for (int i = 0; i < SECTIONS; i++) {
            int pos = (staleCursor + i) % SECTIONS;
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] != sectionStamp(sx, sy, sz)) {
                staleCursor = (pos + 1) % SECTIONS;
                return pos;
            }
        }
        return -1;
    }

    /**
     * [DELTA] P6 (2026-10-20): CUANTOS EMISORES HAY AHORA en la caja (el estado ACTUAL, no el
     * acumulado desde el arranque).
     *
     * <p>Es el numero que dice si el near tier tiene materia prima: si es 0, el campo de
     * irradiancia esta NECESARIAMENTE negro (y con el, no hay luz de bloques, ni sombras de bloques,
     * ni color).
     */
    public static int totalInBox() {
        int n = 0;
        for (int slot = 0; slot < SECTIONS; slot++) {
            n += count(slot);
        }
        return n;
    }

    /** [DELTA] P6 (2026-10-20): cuantas secciones de la caja tienen AL MENOS un emisor. */
    public static int sectionsWithEmittersInBox() {
        int n = 0;
        for (int slot = 0; slot < SECTIONS; slot++) {
            if (count(slot) > 0) {
                n++;
            }
        }
        return n;
    }

    /**
     * [DELTA] P6 (2026-10-20): CUANTAS SECCIONES ESTAN VIEJAS (su slot tiene datos de otra seccion).
     *
     * <p>Si este numero no baja a 0, el near tier no tiene los datos del mundo => su luz no puede
     * existir. Es el numero que hace falta para distinguir "no hay antorchas cerca" de "el barrido
     * no llega".
     */
    public static int staleInBox(int ox, int oy, int oz) {
        int n = 0;
        for (int pos = 0; pos < SECTIONS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int rslot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            if (slotStamp[rslot] != sectionStamp(sx, sy, sz)) {
                n++;
            }
        }
        return n;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /**
     * Lo que el shader va a leer, empaquetado. Es la MISMA fuente que usa la referencia de CPU.
     *
     * <p>[DELTA] F0 (2026-10-19): {@code slot} es el slot del ANILLO de la seccion de MUNDO
     * ({@link VoxelOccupancyBuffer#ringSlot}), no la posicion dentro de la caja.
     */
    public static int packed(int slot, int index) {
        return STAGING_I.get(slot * UINTS_PER_SECTION + index);
    }

    /** [DELTA] F0 (2026-10-19): {@code slot} es el slot del ANILLO (ver {@link #packed}). */
    public static int count(int slot) {
        return STAGING_I.get(slot * UINTS_PER_SECTION);
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /**
     * [DELTA] P4 (2026-10-20): EL HASH DE CONTENIDO DE UNA SECCION (64 bits).
     *
     * <p>Es la otra mitad de la invalidacion del cache de la iluminacion: si los emisores de una
     * seccion (o de su halo) cambian, el valor horneado cambia y la entrada del cache se descarta.
     * Se calcula sobre el STAGING (lo que se subio a la GPU).
     */
    public static long sectionHash(int sx, int sy, int sz) {
        int slot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
        if (slot < 0 || slot >= SECTIONS) {
            return 0L;
        }
        long h = 0x9E3779B97F4A7C15L;
        int n = Math.min(count(slot), MAX_PER_SECTION);
        for (int i = 0; i <= n * 2; i++) {
            h = (h ^ (packed(slot, i) & 0xFFFFFFFFL)) * 0x100000001B3L;
        }
        return h;
    }

    /** El ByteBuffer listo para `recordCopyCmd` (posicion 0, limite = BYTES). */
    public static ByteBuffer staging() {
        STAGING.position(0).limit(BYTES);
        return STAGING;
    }

    public static void traceOnce() {
        if (traced) {
            return;
        }
        traced = true;
        Initializer.LOGGER.info("[SectionEmitters] emisores por seccion: tope={} uints/seccion={} bytes={}",
                MAX_PER_SECTION, UINTS_PER_SECTION, BYTES);
    }

    /**
     * Traza del PRIMER emisor empaquetado, con sus valores crudos.
     *
     * <p>Existe por una razon medida: la primera corrida de C1c dio {@code conEmisores=3} y el campo
     * TODO EN CERO. O sea: la recoleccion encontraba emisores y la lectura no los veia, y "el dato no
     * llego" y "el dato llego con otro empaquetado" se ven IDENTICO (cero). Con u0/u1 en el log se
     * distingue de una: si u0 tiene el nivel en los bits 12..15, el empaquetado esta bien.
     */
    /**
     * [DELTA] 2026-10-19 (noche): TRAZA DE TODOS LOS SLOTS CON EMISORES, con la posicion de MUNDO
     * del primer emisor de cada uno.
     *
     * <p>POR QUE (medido): el log anterior solo decia "hay N emisores" y no WHERE. Con eso no se puede
     * distinguir "la antorcha NO se detecto" de "se detecto pero en otra seccion" (y son fallos
     * opuestos). Este instrumento dice, por slot, la seccion de MUNDO y la posicion exacta del
     * emisor: con eso se ve de una sola vez donde esta (o no esta) la luz.
     */
    public static void traceEmittersOnce() {
        // [DELTA] 2026-10-19 (noche): la traza se repite en CADA tick de la sonda (no solo la
        // primera): la primera vez puede caer ANTES de que la escena este montada => mostraba el
        // spawn y no la escena (medido: asi se estuvo un rato buscando un emisores que si estaba).
        // PERO con un tope: sin el, el log se inunda (600 lineas por corrida) y el dato importante
        // se pierde en el ruido. Solo se imprime si el RESUMEN (la suma de los emisores) cambio.
        int ox = VoxelOccupancyBuffer.originSx();
        long resumen = 0L;
        for (int slot = 0; slot < SECTIONS; slot++) {
            resumen = resumen * 31L + count(slot);
        }
        if (resumen == ultimoResumen) {
            return;
        }
        ultimoResumen = resumen;
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        Initializer.LOGGER.info("[SectionEmitters] TRAZA: origen de la caja (secciones) = ({}, {}, {})",
                ox, oy, oz);
        for (int slot = 0; slot < SECTIONS; slot++) {
            int c = count(slot);
            if (c <= 0) {
                continue;
            }
            // El INVERSO del anillo: los residuos de la seccion de mundo dentro de la caja.
            int rx = slot & (VoxelOccupancyBuffer.BOX_X - 1);
            int rest = slot / VoxelOccupancyBuffer.BOX_X;
            int rz = rest & (VoxelOccupancyBuffer.BOX_Z - 1);
            int ry = (rest / VoxelOccupancyBuffer.BOX_Z) & (VoxelOccupancyBuffer.BOX_Y - 1);
            // La seccion de MUNDO: el residuo + el multiplo de BOX que deja la caja.
            int wx = ox + ((rx - ox) & (VoxelOccupancyBuffer.BOX_X - 1));
            int wy = oy + ((ry - oy) & (VoxelOccupancyBuffer.BOX_Y - 1));
            int wz = oz + ((rz - oz) & (VoxelOccupancyBuffer.BOX_Z - 1));
            int u0 = packed(slot, 1);
            int ex = wx * 16 + (u0 & 15);
            int ey = wy * 16 + ((u0 >> 4) & 15);
            int ez = wz * 16 + ((u0 >> 8) & 15);
            int level = (u0 >> 12) & 15;
            Initializer.LOGGER.info("[SectionEmitters]   slot={} count={} seccion=({}, {}, {}) "
                    + "emisor0=({}, {}, {}) nivel={}", slot, c, wx, wy, wz, ex, ey, ez, level);
        }
    }

    public static void traceFirstEmitter() {
        if (tracedFirst) {
            return;
        }
        tracedFirst = true;
        for (int slot = 0; slot < SECTIONS; slot++) {
            int c = count(slot);
            if (c > 0) {
                int u0 = packed(slot, 1);
                int u1 = packed(slot, 2);
                Initializer.LOGGER.info("[SectionEmitters] primer slot con emisores: slot={} count={} "
                                + "u0=0x{} (x={} y={} z={} nivel={}) u1=0x{} (r={} g={} b={})",
                        slot, c, Integer.toHexString(u0),
                        u0 & 15, (u0 >> 4) & 15, (u0 >> 8) & 15, (u0 >> 12) & 15,
                        Integer.toHexString(u1), u1 & 255, (u1 >> 8) & 255, (u1 >> 16) & 255);
                return;
            }
        }
        Initializer.LOGGER.info("[SectionEmitters] NINGUN slot con emisores todavia (slots={})", collected);
    }

    /** Slots escritos desde el ultimo cambio de caja: cuando llega a SECTIONS, TODO el buffer tiene datos. */
    private static int writtenSinceReset;

    /**
     * true cuando la recoleccion dio al menos una vuelta completa (los 256 slots tienen datos).
     *
     * <p>Existe por una razon MEDIDA: la recoleccion es amortizada (~1 s) y la sonda disparaba a los
     * ~3 frames => comparaba CERO CONTRA CERO y decia OK. Un gate trivialmente verdadero es peor que no
     * tener gate, porque se cita como prueba. El consumidor que necesite datos reales espera a esto.
     *
     * <p>[DELTA] P6 (2026-10-20): el criterio ya NO es "dimos una vuelta" sino "NO HAY SECCIONES
     * VIEJAS": con el anillo, los datos de las secciones que siguen dentro se conservan, y las que
     * entran se refrescan por el sello. Comparar contra el contador de escrituras daba "settled"
     * cuando en realidad faltaba la mitad de la caja.
     */
    public static boolean settled() {
        int ox = VoxelOccupancyBuffer.originSx();
        if (ox == Integer.MIN_VALUE) {
            return false;
        }
        return staleInBox(ox, VoxelOccupancyBuffer.originSy(), VoxelOccupancyBuffer.originSz()) == 0;
    }

    public static String stats() {
        return "emisores: slots=" + collected + " conEmisores=" + sectionsWithEmitters
                + " emisoresTotales=" + emittersTotal
                + " seccionesFaltantes=" + missingSections + " bytes=" + BYTES;
    }
}
