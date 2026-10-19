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
     * Rellena el staging desde la grilla de CPU. ⊘toca la GPU: el que sube es el llamador, con
     * {@code recordCopyCmd} en el command buffer del frame.
     *
     * @return {@code true} si hay contenido nuevo (y por lo tanto hay que subir)
     */
    public static boolean refill(LevelReader level) {
        if (!dirty) {
            return false;
        }
        STAGING.clear();
        int slot = 0;
        for (int y = 0; y < BOX_Y; y++) {
            for (int z = 0; z < BOX_Z; z++) {
                for (int x = 0; x < BOX_X; x++) {
                    if (!VoxelOccupancy.copySection32(level, originSx + x, originSy + y, originSz + z,
                            SCRATCH)) {
                        // Chunk ⊘cargado: se manda la seccion VACIA, ⊘se deja el contenido anterior.
                        // Motivo: dejar lo anterior pone bloques fantasma de otro lado del mundo; el
                        // vacio solo pierde sombra, que es el error que se ve y se puede diagnosticar.
                        missingSections++;
                        Arrays.fill(SCRATCH, 0);
                    }
                    STAGING.position(slot * INTS_PER_SLOT);
                    STAGING.put(SCRATCH);
                    slot++;
                }
            }
        }
        STAGING.rewind();
        dirty = false;
        uploads++;
        return true;
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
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
