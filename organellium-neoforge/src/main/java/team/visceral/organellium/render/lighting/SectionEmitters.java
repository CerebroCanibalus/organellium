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

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.state.BlockState;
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

    /** 1 (count) + 2 (u0,u1) x MAX. El shader hardcodea este 17: los dos lados o ninguno. */
    public static final int UINTS_PER_SECTION = 1 + 2 * MAX_PER_SECTION;

    public static final int SECTIONS = VoxelOccupancyBuffer.SLOTS;
    public static final int BYTES = SECTIONS * UINTS_PER_SECTION * Integer.BYTES;

    private static StorageBuffer buffer;

    private static final ByteBuffer STAGING =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    /** Posicion mutable REUSADA: un `new BlockPos` por bloque serian 4096 allocaciones por seccion. */
    private static final BlockPos.MutableBlockPos POS = new BlockPos.MutableBlockPos();

    private static long collected;
    private static long sectionsWithEmitters;
    private static long missingSections;
    private static boolean traced;

    /** Cursor del refresco incremental + ultimo origen visto (si cambia, el mapeo slot->seccion es viejo). */
    private static int cursor;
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
        int base = VoxelOccupancyBuffer.ringSlot(sx, sy, sz) * UINTS_PER_SECTION;
        int count = 0;
        boolean changed = false;
        if (level != null) {
            int bx0 = sx * 16;
            int by0 = sy * 16;
            int bz0 = sz * 16;
            for (int y = 0; y < 16 && count < MAX_PER_SECTION; y++) {
                for (int z = 0; z < 16 && count < MAX_PER_SECTION; z++) {
                    for (int x = 0; x < 16 && count < MAX_PER_SECTION; x++) {
                        POS.set(bx0 + x, by0 + y, bz0 + z);
                        BlockState state = level.getBlockState(POS);
                        int emission = state.getLightEmission();
                        if (emission <= 0) {
                            continue;
                        }
                        float[] c = EmitterColor.of(state);
                        int r = clamp255(Math.round(c[0] * 255.0f));
                        int g = clamp255(Math.round(c[1] * 255.0f));
                        int b = clamp255(Math.round(c[2] * 255.0f));
                        int p0 = x | (y << 4) | (z << 8) | (emission << 12);
                        int p1 = r | (g << 8) | (b << 16);
                        // [DELTA] C3 (2026-10-19): DETECCION DE CAMBIO. Es lo que hace que el horneado
                        // sea "por cambio" y no "por frame". Se compara ANTES de escribir: el staging ES
                        // el estado anterior, asi que la comparacion es gratis (dos lecturas de int).
                        // POR QUE ACA Y NO EN UN MIXIN DE setBlock: este barrido YA lee todos los
                        // bloques de la seccion (no agrega ni una lectura) y cubre TODAS las causas de
                        // cambio (colocacion, ruptura, explosion, piston, crecimiento), no solo las que
                        // pasan por una funcion concreta.
                        if (STAGING_I.get(base + 1 + count * 2) != p0
                                || STAGING_I.get(base + 2 + count * 2) != p1) {
                            changed = true;
                        }
                        STAGING_I.put(base + 1 + count * 2, p0);
                        STAGING_I.put(base + 2 + count * 2, p1);
                        count++;
                    }
                }
            }
        } else {
            missingSections++;
        }
        if (STAGING_I.get(base) != count) {
            changed = true;
        }
        STAGING_I.put(base, count);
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
            cursor = 0;
            // La caja se movio: el mapeo slot -> seccion es OTRO, asi que el buffer deja de estar
            // asentado hasta que se rehaga entero.
            writtenSinceReset = 0;
        }
        int n = Math.max(1, Math.min(slotsPerFrame, SECTIONS));
        for (int i = 0; i < n; i++) {
            int slot = cursor;
            cursor = (cursor + 1) % SECTIONS;
            int x = slot % VoxelOccupancyBuffer.BOX_X;
            int rest = slot / VoxelOccupancyBuffer.BOX_X;
            int z = rest % VoxelOccupancyBuffer.BOX_Z;
            int y = rest / VoxelOccupancyBuffer.BOX_Z;
            writeSlot(level, slot, originSx + x, originSy + y, originSz + z);
        }
        if (cb != null) {
            buffer().reset();
            buffer().recordCopyCmd(staging());
            uploads++;
        }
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
     */
    public static boolean settled() {
        return writtenSinceReset >= SECTIONS;
    }

    public static String stats() {
        return "emisores: slots=" + collected + " conEmisores=" + sectionsWithEmitters
                + " emisoresTotales=" + emittersTotal
                + " seccionesFaltantes=" + missingSections + " bytes=" + BYTES;
    }
}
