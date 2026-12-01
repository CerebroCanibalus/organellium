// [DELTA] S5-V (2026-11-23): LA AUTORIDAD DE LOS DATOS, EN GPU. (⌒‿⌒)
//
// QUE ARREGLA: "el bloom a veces traspasa bloques, sobre todo cuando estan cargando las luces".
// La rejilla de ocupacion y el registro de emisores viven en el ANILLO, y el anillo REUTILIZA el
// slot de una seccion por otra. Mientras un slot no se ha refrescado, su contenido es de OTRA
// seccion: el rayo de oclusion lo lee como "aire" (la luz pasa) y el emisor de otra parte aparece
// como un fantasma. Las dos cosas se VEN y no dejan rastro en ningun log.
//
// LA POLITICA: "un no lo se NO deja pasar luz". Un slot cuyo sello no corresponde a la seccion que
// le toca se declara NO VALIDO, y el shader lo trata como OPACO (bloom/splat) o como SIN EMISORES
// (horneado). Es el mismo criterio de "un no lo se se HORNEA" (landmine 169), pero del lado de la
// lectura: no se inventa luz que no se puede demostrar.
//
// POR QUE UN BUFFER APARTE Y NO UNA WORD EXTRA EN LA GRILLA: la grilla son 8 MB y su layout esta
// espejado en CUATRO sitios (`organellium_atlas.glsl`, `terrain.fsh`, `terrain_fade.fsh` y
// `VoxelOccupancyBuffer`). Meter una word por slot obliga a tocar el DDA del terreno y el hash del
// cache (que NO debe llevar la validez: es volatil). 32 KB aparte se suben solos y solo los leen
// los tres shaders que lo necesitan. (o_-)
//
// EL COSTE: 8.000 uints = 32 KB. La subida es BAJO DEMANDA (solo cuando un bit cambia) y el
// recalculo completo (8.000 x 2 comparaciones de sello) corre UNA vez por movimiento de caja,
// no por frame.
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;

/**
 * La validez de cada slot del anillo, en GPU: <b>bit 0 = la rejilla de ocupacion es de su seccion</b>,
 * <b>bit 1 = el registro de emisores es de su seccion</b>.
 *
 * <p>Los bits los ponen los dos duenos del dato al escribir ({@link VoxelOccupancyBuffer#refreshSection}
 * y {@link SectionEmitters#writeSlot}) y los quita {@link #recalcular} cuando la caja se mueve y el
 * slot pasa a representar otra seccion. El shader solo LEE.</p>
 */
public final class ValidezSlots {

    /** El bit de la rejilla de ocupacion (lo lee la oclusion). */
    public static final int BIT_OCUPACION = 1;
    /** El bit del registro de emisores (lo lee el horneado y el bloom). */
    public static final int BIT_EMISORES = 2;

    public static final int SLOTS = VoxelOccupancyBuffer.SLOTS;
    public static final int BYTES = SLOTS * Integer.BYTES;

    private static StorageBuffer buffer;

    /** Staging reusado (mismo patron que la grilla: no se asigna por subida). */
    private static final ByteBuffer STAGING_BYTES =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING = STAGING_BYTES.asIntBuffer();

    /** Hay bits que la GPU todavia no tiene. */
    private static boolean pendiente;
    private static int subidas;

    private ValidezSlots() {
    }

    /** Enciende los bits dados en el slot. Idempotente: si ya estaban, no marca subida. (o_-) */
    public static void marcar(int slot, int bits) {
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        int antes = STAGING.get(slot);
        int ahora = antes | bits;
        if (ahora != antes) {
            STAGING.put(slot, ahora);
            pendiente = true;
        }
    }

    /** Apaga los bits dados en el slot. (o_-) */
    public static void limpiar(int slot, int bits) {
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        int antes = STAGING.get(slot);
        int ahora = antes & ~bits;
        if (ahora != antes) {
            STAGING.put(slot, ahora);
            pendiente = true;
        }
    }

    /**
     * RECALCULA TODA LA MASCARA PARA LA CAJA DADA. Se llama UNA vez por movimiento de caja (no por
     * frame): recorre las posiciones de la caja, pregunta a los DOS duenos si el sello de su slot
     * coincide con la seccion que le toca, y escribe el resultado.
     *
     * <p>Es un recorrido de 8.000 posiciones con dos comparaciones de {@code long} cada una: menos de
     * 0,1 ms, y solo cuando el jugador cambia de seccion. (⌒‿⌒)</p>
     */
    public static void recalcular(int ox, int oy, int oz) {
        // [DELTA] F0 (2026-11-24): la foto se toma ENTERA en cada recorrido, asi que el contador
        // dice "de las 8.000, cuantas y por que" y no un acumulado que no se puede comparar. (o_-)
        EstadoSeccion.reiniciar();
        for (int pos = 0; pos < SLOTS; pos++) {
            int x = pos % VoxelOccupancyBuffer.BOX_X;
            int rest = pos / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            int sx = ox + x;
            int sy = oy + y;
            int sz = oz + z;
            int slot = VoxelOccupancyBuffer.ringSlot(sx, sy, sz);
            int v = 0;
            // [DELTA] F0 (2026-11-24): los dos bits salen de la PUERTA UNICA y el motivo se cuenta.
            // La conducta es la misma: `tieneOcupacion` == slotAlDia + slotConDato, y el bit de
            // emisores es el del sello. (o_-)
            EstadoSeccion.contar(EstadoSeccion.estado(slot, sx, sy, sz));
            if (EstadoSeccion.tieneOcupacion(slot, sx, sy, sz)) {
                v |= BIT_OCUPACION;
            }
            if (EstadoSeccion.tieneEmisores(slot, sx, sy, sz)) {
                v |= BIT_EMISORES;
            }
            if (STAGING.get(slot) != v) {
                STAGING.put(slot, v);
                pendiente = true;
            }
        }
    }

    /** Los bits del slot (para tests y para el espejo de la sonda). (o_-) */
    public static int bits(int slot) {
        if (slot < 0 || slot >= SLOTS) {
            return 0;
        }
        return STAGING.get(slot);
    }

    /** El trabajo por frame: sube el buffer si algun bit cambio. */
    public static void tick(VkCommandBuffer cb) {
        if (!pendiente || cb == null) {
            return;
        }
        buffer().reset();
        buffer().recordCopyCmd(staging());
        pendiente = false;
        subidas++;
    }

    /** Otro mundo: ningun slot es valido hasta que se relea (mismo criterio que la grilla). (x_x) */
    public static void reiniciar() {
        for (int i = 0; i < SLOTS; i++) {
            STAGING.put(i, 0);
        }
        pendiente = true;
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            // HOST_MEM: la CPU escribe el staging y la GPU lo lee por transferencia (igual que la
            // grilla de ocupacion; no hace falta VRAM propia para 32 KB). (o_-)
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /** El ByteBuffer listo para {@code recordCopyCmd} (posicion 0, limite = BYTES). */
    public static ByteBuffer staging() {
        STAGING_BYTES.position(0).limit(BYTES);
        return STAGING_BYTES;
    }

    public static String stats() {
        // [DELTA] S5-V (2026-11-23): el numero que se publica es el del STAGING, no el contador del
        // ultimo `recalcular`. MEDIDO: con el contador, la linea decia `ocupacion=6460` congelado
        // mientras el barrido seguia marcando; el dato era del movimiento, no del estado. (x_x)
        int oc = 0;
        int em = 0;
        for (int i = 0; i < SLOTS; i++) {
            int v = STAGING.get(i);
            if ((v & BIT_OCUPACION) != 0) {
                oc++;
            }
            if ((v & BIT_EMISORES) != 0) {
                em++;
            }
        }
        return "validez: slots=" + SLOTS + " bytes=" + BYTES + " subidas=" + subidas
                + " ocupacion=" + oc + " emisores=" + em + " pendiente=" + pendiente;
    }
}
