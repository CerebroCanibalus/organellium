// [DELTA] L1 (2026-10-19): la grilla de ocupacion EN LA GPU. Ver docs/plans/luz-fases.md.
//
// POR QUE UNA CAJA FIJA Y NO UN HASH:
//   El shader tiene que encontrar la seccion que contiene una posicion de MUNDO. Con un hash habria
//   que implementarlo en GLSL (y que coincida EXACTAMENTE con el de Java: dos verdades). Con una caja
//   de NX x NY x NZ secciones el indice es aritmetica directa:
//       sx = floor((worldX - originX) / 16)  =>  slot = ((sy * BOX_Z) + sz) * BOX_X + sx
//   Sin busqueda, sin hash, sin desajuste posible entre los dos lados.
//
// POR QUE 128 KB Y NO MAS: 256 secciones x 128 uint32 x 4 B = 131.072 B. El presupuesto de luz puntual
// es LOCAL (la luz llega ~32 bloques) => una caja de 128x64x128 bloques sobra, y 128 KB es calderilla
// al lado de la geometria (cientos de MB).
//
// POR QUE SE SUBE POR EVENTO Y NO POR FRAME: la caja solo cambia cuando el JUGADOR cambia de seccion.
// Reconstruirla por frame seria pagar 256 x 128 lecturas de chunk 60 veces por segundo para escribir
// lo mismo. `dirty` es todo el control de flujo que hace falta.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;

import net.minecraft.world.level.LevelReader;
import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * La {@link VoxelOccupancy} empaquetada en un {@link StorageBuffer} para que el shader la lea.
 *
 * <p>Layout (std430): {@code uint words[256][128]} — 128 uint32 por seccion, en el MISMO orden de bits
 * que el {@code long[]} de CPU (vista little-endian). El indice de slot lo calcula el shader con la
 * formula del encabezado.
 */
public final class VoxelOccupancyBuffer {

    public static final int BOX_X = 8;
    public static final int BOX_Y = 4;
    public static final int BOX_Z = 8;
    /** 256 secciones: 128x64x128 bloques. */
    public static final int SLOTS = BOX_X * BOX_Y * BOX_Z;
    public static final int INTS_PER_SLOT = VoxelOccupancy.WORDS32_PER_SECTION;
    /** 131.072 B. */
    public static final int BYTES = SLOTS * INTS_PER_SLOT * Integer.BYTES;

    private static StorageBuffer buffer;

    /** Staging reusado: ⊘se asigna por subida (la subida ya es rara, pero ⊘hay razon para basura). */
    private static final ByteBuffer STAGING_BYTES =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    /**
     * Vista de ints del MISMO contenido que {@link #STAGING_BYTES}. Son dos objetos con posicion y
     * limite INDEPENDIENTES pero memoria COMPARTIDA: por eso hay que rebobinar los dos. (⊘se puede
     * castear uno al otro: son clases hermanas, el cast ni compila.)
     */
    private static final IntBuffer STAGING = STAGING_BYTES.asIntBuffer();

    private static final int[] SCRATCH = new int[INTS_PER_SLOT];

    private static int originSx = Integer.MIN_VALUE;
    private static int originSy;
    private static int originSz;
    private static boolean dirty = true;
    /** Slot por el que va el refresco incremental. -1 = la caja cambio y hay que rehacerla. */
    private static int rebuildCursor;

    private static long uploads;
    private static long missingSections;

    private VoxelOccupancyBuffer() {
    }

    /**
     * Fija la caja centrada en la seccion dada. Si el origen cambio, marca sucio.
     *
     * @return {@code true} si la caja cambio
     */
    public static boolean ensureAnchor(int anchorSx, int anchorSy, int anchorSz) {
        int ox = anchorSx - BOX_X / 2;
        int oy = anchorSy - BOX_Y / 2;
        int oz = anchorSz - BOX_Z / 2;
        if (ox != originSx || oy != originSy || oz != originSz) {
            originSx = ox;
            originSy = oy;
            originSz = oz;
            dirty = true;
            rebuildCursor = 0;
            return true;
        }
        return false;
    }

    public static int originSx() {
        return originSx;
    }

    public static int originSy() {
        return originSy;
    }

    public static int originSz() {
        return originSz;
    }

    /**
     * El trabajo por frame: refresca {@code slotsPerFrame} slots (round-robin) y sube el buffer.
     *
     * <p><b>Por que incremental y ⊘"por evento"</b>: la version anterior subia la caja solo cuando el
     * jugador cambiaba de seccion, y eso deja la grilla VIEJA cuando cambia el mundo (poner un bloque,
     * romperlo, una explosion). Rehacerla entera de golpe son 256 x 4096 = 1,05M lecturas de bloque
     * (~7 ms): ⊘se puede por frame. Repartida en 4 slots/frame son ~16k lecturas (~0,1 ms), y la caja
     * entera se refresca en ~1 segundo a 60 fps. El mundo ⊘cambia mas rapido que eso.
     *
     * <p><b>Por que la subida SIEMPRE</b>: {@code recordCopyCmd} APPENDEA ({@code usedBytes += size}),
     * asi que sin {@code reset()} el buffer crece sin techo. 128 KB de memcpy son ~10 us contra un
     * frame de 16 ms = 0,06%. Es el mismo patron que el vendor en {@code LodCulling.prepareAabbFrame}.
     */
    public static void tick(LevelReader level, int anchorSx, int anchorSy, int anchorSz,
                            VkCommandBuffer cb, int slotsPerFrame) {
        ensureAnchor(anchorSx, anchorSy, anchorSz);
        int n = Math.max(1, Math.min(slotsPerFrame, SLOTS));
        for (int i = 0; i < n; i++) {
            writeSlot(level, rebuildCursor);
            rebuildCursor = (rebuildCursor + 1) % SLOTS;
        }
        if (cb != null) {
            buffer().reset();
            buffer().recordCopyCmd(staging());
            uploads++;
        }
    }

    /** Escribe un slot del staging desde la grilla de CPU. El mapeo slot -> (x,y,z) es el del shader. */
    private static void writeSlot(LevelReader level, int slot) {
        int x = slot % BOX_X;
        int rest = slot / BOX_X;
        int z = rest % BOX_Z;
        int y = rest / BOX_Z;
        if (!VoxelOccupancy.copySection32(level, originSx + x, originSy + y, originSz + z, SCRATCH)) {
            // Chunk ⊘cargado: se manda la seccion VACIA, ⊘se deja el contenido anterior. Motivo: dejar
            // lo anterior pone bloques fantasma de otro lado del mundo; el vacio solo pierde sombra,
            // que es el error que se ve y se puede diagnosticar.
            missingSections++;
            Arrays.fill(SCRATCH, 0);
        }
        // [DELTA] C3 (2026-10-19): DETECCION DE CAMBIO -> el CAMPO se re-hornea SOLO si la solidez
        // cambio. Importa aunque no haya ningun emisor nuevo: una pared nueva cambia las SOMBRAS (es el
        // termino de oclusion del horneado). Se compara contra el staging, que ES el estado anterior.
        int base = slot * INTS_PER_SLOT;
        boolean changed = false;
        for (int i = 0; i < INTS_PER_SLOT; i++) {
            if (STAGING.get(base + i) != SCRATCH[i]) {
                changed = true;
                break;
            }
        }
        STAGING.position(base);
        STAGING.put(SCRATCH);
        if (changed) {
            OrganelliumField.markDirtyAround(slot);
        }
    }

    /**
     * Checksum del contenido ACTUAL del staging: {@code {suma de palabras, bits solidos, palabras no
     * cero}}. Es contra lo que se compara lo que la GPU leyo.
     *
     * <p>Se calcula sobre el STAGING y no sobre la grilla de CPU a proposito: lo que hay que verificar
     * es lo que <b>se subio</b>, no lo que hay en la cache.
     */
    public static long[] checksum() {
        // [DELTA] L1: la suma se acumula en 32 BITS (int, con vuelta), NO en 64.
        //
        // MEDIDO (costo 1 corrida): el shader suma en `uint` (32 bits, con vuelta) y la CPU sumaba en
        // 64 => los dos numeros NO PUEDEN coincidir. El sintoma fue exactamente ese y es diagnostico
        // por si solo: `bits` y `nonZero` coincidian EXACTO (no tienen vuelta) y `sum` no. O sea: la
        // verificacion estaba mal, el transporte estaba bien. (o_O)
        int sum32 = 0;
        long bits = 0L;
        long nonZero = 0L;
        for (int i = 0; i < SLOTS * INTS_PER_SLOT; i++) {
            int w = STAGING.get(i);
            sum32 += w;
            bits += Integer.bitCount(w);
            if (w != 0) {
                nonZero++;
            }
        }
        return new long[]{Integer.toUnsignedLong(sum32), bits, nonZero};
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /**
     * [DELTA] C1b (2026-10-19): solidez de un bloque del box, leyendo el STAGING.
     *
     * <p>Es el ESPEJO de {@code orgSolid} del {@code terrain.fsh} y del {@code solidRel} del
     * {@code field_bake.csh}: mismo orden de bits ({@code idx = (y << 8) | (z << 4) | x}), misma formula
     * de slot y misma politica para lo que cae FUERA de la caja (sin dato = no ocluye, que es mejor que
     * ocluir de mas).
     *
     * <p>Existe para la REFERENCIA de CPU del horneado: si el march de la oclusion difiere un solo
     * bloque entre los dos lados, la sonda reporta un DESAJUSTE que no es un bug de transporte.
     */
    public static boolean solidRel(int bx, int by, int bz) {
        if (bx < 0 || by < 0 || bz < 0
                || bx >= BOX_X * 16 || by >= BOX_Y * 16 || bz >= BOX_Z * 16) {
            return false;
        }
        int slot = ((((by >> 4) * BOX_Z) + (bz >> 4)) * BOX_X) + (bx >> 4);
        int idx = (((by & 15) << 8) | ((bz & 15) << 4) | (bx & 15));
        int w = STAGING.get(slot * INTS_PER_SLOT + (idx >> 5));
        return (w & (1 << (idx & 31))) != 0;
    }

    /** El ByteBuffer listo para {@code recordCopyCmd} (posicion 0, limite = BYTES). */
    public static ByteBuffer staging() {
        STAGING_BYTES.position(0).limit(BYTES);
        return STAGING_BYTES;
    }

    public static void clear() {
        dirty = true;
        originSx = Integer.MIN_VALUE;
    }

    public static String stats() {
        return "ssbo grilla: origen=(" + originSx + "," + originSy + "," + originSz + ")"
                + " slots=" + SLOTS
                + " bytes=" + BYTES
                + " subidas=" + uploads
                + " secciones_faltantes=" + missingSections
                + " dirty=" + dirty;
    }
}
