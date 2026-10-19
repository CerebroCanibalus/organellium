// [DELTA] C1 (2026-10-19): EL CAMPO DE IRRADIANCIA en la GPU -- horneado + referencia de CPU.
// [DELTA] C3 (2026-10-19): AMORTIZADO POR SECCION + FALLOFF LARGO.
// Ver docs/plans/luz-vigente.md (C1, C3).
//
// QUE ES: el reemplazo del lightmap. En vez de una tabla 2D (nivelBloque, nivelCielo) que NO PUEDE
// llevar color (la tabla es 2D: aplica el mismo color a todas las posiciones con ese nivel), un
// volumen espacial con RGB. El color sale del propio bloque, la oclusion sale de la grilla de L1 y los
// rebotes salen de iterar con el albedo.
//
// POR QUE MEDIA RESOLUCION (1 muestra cada 2 bloques) Y NO ES UN COMPROMISO: es la resolucion EFECTIVA
// del smooth lighting de vanilla, que promedia 4 voxeles por vertice. El atlas OBLIGA a `texelFetch`
// (con filtrado del hardware un texel del borde interpola con el tile VECINO, que es otra zona del
// mundo => costura); la SUAVIDAD la da la interpolacion MANUAL en el fragment (ver terrain.fsh).
//
// ARITMETICA ENTERA: la verificacion compara la textura contra esta referencia. Con enteros la
// comparacion es EXACTA. Con floats seria una tolerancia, y una tolerancia esconde justo el bug que
// hay que encontrar (leccion #3 de L1).
//
// [DELTA] C3: POR QUE AMORTIZADO. El horneado original recorria el atlas ENTERO (131.072 muestras)
// TODOS los frames para reescribir el mismo resultado: la luz cambia poco (premisa de todo el plan) y
// volver a hornear lo que no cambio es trabajo tirado. Con el falloff largo (que multiplica el costo
// por muestra) deja de ser despreciable => la CPU mantiene la lista de SECCIONES SUCIAS y se manda UN
// dispatch por seccion (con el slot en un push constant). El costo por frame pasa a ser proporcional a
// lo que cambio, que casi siempre es nada.
package team.visceral.organellium.render.lighting;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import net.vulkanmod.vulkan.util.MappedBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBufferMemoryBarrier;
import org.lwjgl.vulkan.VkCommandBuffer;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_MEMORY_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_READ_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_SHADER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_ACCESS_TRANSFER_WRITE_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_BUFFER;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_GENERAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_ALL_COMMANDS_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT;
import static org.lwjgl.vulkan.VK10.VK_PIPELINE_STAGE_TRANSFER_BIT;
import static org.lwjgl.vulkan.VK10.VK_QUEUE_FAMILY_IGNORED;
import static org.lwjgl.vulkan.VK10.VK_WHOLE_SIZE;
import static org.lwjgl.vulkan.VK10.vkCmdPipelineBarrier;

/**
 * El campo de irradiancia: la textura que va a reemplazar al lightmap.
 *
 * <p>Layout del atlas (1024 x 128, {@code R8G8B8A8_UINT}): 256 tiles de 64x8. Un tile = los 8 cortes
 * de 8x8 de una seccion, puestos en fila. La seccion de un slot sale de la MISMA formula que
 * {@link VoxelOccupancyBuffer} y que {@code orgSolid} del {@code terrain.fsh}: si divergen, la luz cae
 * en la seccion equivocada.
 */
public final class OrganelliumField {

    /** Kill-switch con el patron `?` del proyecto: default TRUE, `-D...=false` lo apaga. */
    public static final boolean ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field", "true"));

    /**
     * Kill-switch del MUESTREO (no del horneado): {@code -Dorganellium.light.field.sample=false} deja el
     * horneado corriendo pero el fragment vuelve a leer el lightmap de vanilla.
     *
     * <p>Existe para poder A/B el efecto VISUAL sin apagar el compute. Y esta ACOPLADO con el VERTEX del
     * terreno: con el muestreo apagado, el vertex vuelve a leer el eje de BLOQUE de la tabla (uniform
     * {@code u_FieldSky}), o el mundo quedaria sin luz de bloque (el terreno no la lee cuando el campo
     * es dueno de ella).
     */
    public static final boolean SAMPLE =
            !"false".equalsIgnoreCase(System.getProperty("organellium.light.field.sample", "true"));

    /**
     * MODO DEBUG (instrumento, default OFF): el fragment pinta la luz del campo CRUDA, sin composicion
     * ni lightmap. Existe para separar dos fallos que se ven IDENTICO (pantalla negra):
     * <b>"el campo no llega al shader"</b> y <b>"llega y la composicion lo tapa"</b>.
     *
     * <p>Señaliza por {@code u_OrgField.w} = 2 (el mismo uniform del origen): no agrega ni un uniform
     * nuevo, que en este backend son TRES lugares coordinados (campo Java + entrada en Uniforms +
     * miembro GLSL) y un cuarto lugar es una cuarta forma de romperlo.
     */
    public static final boolean DEBUG =
            Boolean.getBoolean("organellium.light.field.debug");

    /**
     * ALCANCE de la luz, en bloques. Override de instrumento; por defecto sigue el radio que el JUGADOR
     * configura para la luz dinamica ({@code DynLightRadius}, 32..512) recortado a la caja.
     *
     * <p>Por que el mismo numero: es el mismo termino fisico (la luz de un emisor) y tiene que llegar
     * igual desde una antorcha colocada y desde una en la mano, o el jugador ve DOS luces distintas.
     */
    private static final int RANGE_OVERRIDE = Integer.getInteger("organellium.light.field.range", -1);

    /** Tope del alcance: mas alla, la caja (128x64x128) no alcanza a contener la luz. */
    public static final int RANGE_MAX = 48;

    /**
     * Cuantas secciones sucias se hornean por frame. El trabajo total de un cambio (el halo, ver
     * {@link #markDirtyAround}) es de decenas de secciones => se termina en decimas de segundo.
     */
    private static final int BAKES_PER_FRAME =
            Integer.getInteger("organellium.light.field.bakesPerFrame", 8);

    public static final int BOX_X = VoxelOccupancyBuffer.BOX_X;
    public static final int BOX_Y = VoxelOccupancyBuffer.BOX_Y;
    public static final int BOX_Z = VoxelOccupancyBuffer.BOX_Z;
    public static final int SLOTS = VoxelOccupancyBuffer.SLOTS;

    /** 8 x 8 x 8 por seccion: media resolucion (1 muestra cada 2 bloques). */
    public static final int LATTICE = 8;
    public static final int SAMPLES_PER_SECTION = LATTICE * LATTICE * LATTICE;
    public static final int TOTAL_SAMPLES = SLOTS * SAMPLES_PER_SECTION;

    /** El atlas: 16 tiles por fila, cada tile de 64x8. */
    public static final int TILES_PER_ROW = 16;
    public static final int TILE_W = 64;
    public static final int TILE_H = 8;
    public static final int ATLAS_W = TILES_PER_ROW * TILE_W;
    public static final int ATLAS_H = TILES_PER_ROW * TILE_H;
    public static final int TEXELS = ATLAS_W * ATLAS_H;

    /** 131.072 muestras x 4 B = 512 KB. Es calderilla al lado de la geometria. */
    public static final int BYTES = TEXELS * Integer.BYTES;

    /** Slot del selector de texturas = binding del `@Sampler` en TerrainPipelineBase. */
    public static final int SLOT = 6;
    /** Nombre del uniform por el que se resuelve el origen (vec4f_uniformMap). */
    public static final String UNIFORM = "u_OrgField";

    /** xyz = origen de la caja en bloques RELATIVO A CAMARA; w = habilitado. */
    private static final MappedBuffer ORG = new MappedBuffer(4 * Float.BYTES);

    private static final int WORKGROUP = 64;
    /** Push constant del horneado: {slot, range} = 8 bytes. Un dispatch = una seccion. */
    private static final int PUSH_SIZE = 2 * Integer.BYTES;
    private static final ByteBuffer PUSH = ByteBuffer.allocateDirect(PUSH_SIZE).order(ByteOrder.nativeOrder());

    private static VulkanImage image;
    private static ComputePipeline bakePipeline;
    private static boolean pipelineFailed;
    private static boolean layoutReady;
    private static long bakes;

    // ---- [DELTA] C3: la lista de secciones sucias ----
    /** Una bandera por slot. La cola es la lista compacta (el barrido de 256 es gratis, pero la cola
     * evita recorrer las 256 por frame solo para encontrar las pocas sucias). */
    private static final boolean[] DIRTY = new boolean[SLOTS];
    private static final int[] QUEUE = new int[SLOTS];
    private static int queueCount;
    private static long bakesTotal;
    private static long bakesSkippedFrames;
    /** [DELTA] 2026-10-19: cuantas veces se movio la caja (telemetria del ancla; ver `tick`). */
    private static long boxMoves;

    /** Ultimo origen visto: si la caja se movio, el mapeo slot -> seccion es OTRO => todo sucio. */
    private static int lastOriginSx = Integer.MIN_VALUE;
    private static int lastOriginSy;
    private static int lastOriginSz;
    /** Ultimo alcance horneado: si cambia, TODOS los valores guardados son de otro falloff. */
    private static int lastRange = -1;

    /**
     * [DELTA] C3: candado de la cola de sucios. Los EVENTOS de bloque (colocar/romper) llegan en el
     * hilo del SERVIDOR y el horneado corre en el del RENDER (mismo JVM en singleplayer): sin candado,
     * `queueCount` se corrompe y una seccion marcada se pierde (o el indice se sale del array). El
     * candado se toma pocas veces por cambio, no por frame.
     */
    private static final Object DIRTY_LOCK = new Object();

    /**
     * [DELTA] C3: posiciones de bloque que cambiaron, pendientes de traducir a secciones sucias.
     *
     * <p><b>Por que una cola y no marcar directo desde el evento</b>: `BlockEvent.BreakEvent` y
     * `EntityPlaceEvent` se disparan ANTES del cambio. Marcar ahi haria hornear el estado VIEJO y la
     * actualizacion real volveria a esperar el barrido de la grilla (~1 s). Con la cola, el drenado
     * ocurre en el tick del render SIGUIENTE, cuando el mundo ya cambio.
     */
    private static final int[] PENDING_BLOCKS = new int[256 * 3];
    private static int pendingBlocks;

    private static boolean traced;
    /** Traza de `u_OrgField`: se loguea cuando CAMBIA (bounded), para poder verificarlo en el momento
     * de la foto y no solo en el primer frame. */
    private static int originLogs;
    private static int lastLoggedX = Integer.MIN_VALUE;
    private static int lastLoggedY;
    private static int lastLoggedZ;

    private OrganelliumField() {
    }

    public static VulkanImage image() {
        return image;
    }

    public static boolean ready() {
        return image != null && layoutReady;
    }

    /** El alcance EFECTIVO de la luz, en bloques. */
    public static int range() {
        if (RANGE_OVERRIDE > 0) {
            return Math.max(4, Math.min(RANGE_MAX, RANGE_OVERRIDE));
        }
        int player = team.visceral.organellium.render.chunk.DynLightState.radiusBlocks();
        return Math.max(4, Math.min(RANGE_MAX, player));
    }

    /** Cuantos anillos de secciones hay que mirar (y marcar sucios) para cubrir el alcance. */
    public static int halo() {
        int nb = (range() + 15) / 16;
        return Math.max(1, Math.min(4, nb));
    }

    /**
     * El trabajo por frame: asegura la textura y hornea las secciones SUCIAS (hasta
     * {@link #BAKES_PER_FRAME}).
     */
    public static void tick(VkCommandBuffer cb) {
        if (!ENABLED || cb == null) {
            return;
        }
        try {
            if (!ensureImage() || !ensurePipeline()) {
                return;
            }
            int sx = VoxelOccupancyBuffer.originSx();
            int sy = VoxelOccupancyBuffer.originSy();
            int sz = VoxelOccupancyBuffer.originSz();
            int range = range();
            if (sx != lastOriginSx || sy != lastOriginSy || sz != lastOriginSz || range != lastRange) {
                // La caja se movio (el mapeo slot -> seccion es otro) o cambio el alcance (todos los
                // valores guardados son de otro falloff) => TODO el campo quedo viejo.
                lastOriginSx = sx;
                lastOriginSy = sy;
                lastOriginSz = sz;
                lastRange = range;
                markDirtyAll();
                // [DELTA] 2026-10-19: TELEMETRIA del movimiento de caja. Es el instrumento del bug
                // "formas de bloques que fluctuan": el ancla (VoxelOccupancyProbe) puede OSCILAR en un
                // borde de seccion y esto se dispara por frame (256 secciones sucias cada vez). Sin esta
                // linea, "se mueve cada 16 bloques" y "se mueve cada frame" se ven IDENTICO desde afuera
                // (las dos son "el campo se ve raro"). Bounded: 20 lineas + 1 cada 50.
                boxMoves++;
                if (boxMoves <= 20 || boxMoves % 50 == 0) {
                    Initializer.LOGGER.info("[OrganelliumField] caja movida #{}: origen=({},{},{}) "
                                    + "alcance={} => {} secciones sucias (si esto aparece muchas veces por "
                                    + "segundo, el ANCLA esta oscilando: -Dorganellium.light.box.sticky)",
                            boxMoves, sx, sy, sz, range, SLOTS);
                }
            }
            drainBlockChanges();
            bake(cb, range);
            // El fragment lo lee como sampler: el binding tiene que estar puesto CADA frame (el
            // selector puede rebindearse, y `bindShaderTextures` corre antes de cada dibujo del
            // terreno). `bindOwnedTexture` marca el slot para que ese rebind NO lo pise con blanco.
            VTextureSelector.bindOwnedTexture(SLOT, image);
        } catch (Throwable t) {
            pipelineFailed = true;
            Initializer.LOGGER.error("[OrganelliumField] el horneado fallo", t);
        }
    }

    /**
     * Anota un bloque que cambio (lo llaman los eventos de colocacion/ruptura). NO marca sucio todavia:
     * ver {@link #PENDING_BLOCKS}.
     */
    public static void noteBlockChange(int x, int y, int z) {
        synchronized (DIRTY_LOCK) {
            if (pendingBlocks + 3 <= PENDING_BLOCKS.length) {
                PENDING_BLOCKS[pendingBlocks++] = x;
                PENDING_BLOCKS[pendingBlocks++] = y;
                PENDING_BLOCKS[pendingBlocks++] = z;
            }
        }
    }

    /** Traduce los cambios anotados a secciones sucias. Corre en el tick del render. */
    private static void drainBlockChanges() {
        int[] scratch = new int[3 * 64];
        while (true) {
            int n;
            synchronized (DIRTY_LOCK) {
                n = Math.min(64, pendingBlocks / 3);
                if (n == 0) {
                    return;
                }
                System.arraycopy(PENDING_BLOCKS, 0, scratch, 0, n * 3);
                int rest = pendingBlocks - n * 3;
                System.arraycopy(PENDING_BLOCKS, n * 3, PENDING_BLOCKS, 0, rest);
                pendingBlocks = rest;
            }
            for (int i = 0; i < n; i++) {
                markDirtyAtBlock(scratch[i * 3], scratch[i * 3 + 1], scratch[i * 3 + 2]);
            }
        }
    }

    /** Marca una seccion (y su halo) como sucia: su luz y su oclusion cambiaron. */
    public static void markDirtyAround(int slot) {
        if (slot < 0 || slot >= SLOTS) {
            return;
        }
        int x = slot % BOX_X;
        int rest = slot / BOX_X;
        int z = rest % BOX_Z;
        int y = rest / BOX_Z;
        int nb = halo();
        for (int dy = -nb; dy <= nb; dy++) {
            for (int dz = -nb; dz <= nb; dz++) {
                for (int dx = -nb; dx <= nb; dx++) {
                    int nx = x + dx;
                    int ny = y + dy;
                    int nz = z + dz;
                    if (nx < 0 || nx >= BOX_X || ny < 0 || ny >= BOX_Y || nz < 0 || nz >= BOX_Z) {
                        continue;
                    }
                    pushDirty(((ny * BOX_Z) + nz) * BOX_X + nx);
                }
            }
        }
    }

    /**
     * Marca sucio por POSICION DE BLOQUE de MUNDO. Lo usan los eventos de colocacion/ruptura (via
     * instantanea, sin esperar el barrido de la grilla) y el refresco de la grilla.
     */
    public static void markDirtyAtBlock(int worldX, int worldY, int worldZ) {
        int ox = VoxelOccupancyBuffer.originSx();
        int oy = VoxelOccupancyBuffer.originSy();
        int oz = VoxelOccupancyBuffer.originSz();
        if (ox == Integer.MIN_VALUE) {
            return;
        }
        int sx = (worldX >> 4) - ox;
        int sy = (worldY >> 4) - oy;
        int sz = (worldZ >> 4) - oz;
        if (sx < 0 || sx >= BOX_X || sy < 0 || sy >= BOX_Y || sz < 0 || sz >= BOX_Z) {
            return;                       // fuera de la caja: el campo no la cubre
        }
        markDirtyAround(((sy * BOX_Z) + sz) * BOX_X + sx);
    }

    /**
     * Todo el atlas. Se usa al mover la caja y al cambiar el alcance.
     *
     * <p>[DELTA] 2026-10-19: ORDEN POR DISTANCIA AL JUGADOR. La cola se consume del FONDO (LIFO), asi
     * que para que lo PRIMERO que se hornee sea lo que el jugador esta mirando, se empuja del mas LEJOS
     * al mas cerca. Sin esto, al mover la caja (que marca las 256 secciones) el areaVisible tardaba
     * 0,53 s en corregirse => el General veia "luz que se filtra cerca mio" y "fluctua".
     *
     * <p>El centro de la caja ES el jugador (el ancla es su seccion) => no hace falta Minecraft aca.
     */
    public static void markDirtyAll() {
        int cx = VoxelOccupancyBuffer.originSx() + BOX_X / 2;
        int cy = VoxelOccupancyBuffer.originSy() + BOX_Y / 2;
        int cz = VoxelOccupancyBuffer.originSz() + BOX_Z / 2;
        // Selection sort por distancia DESCENDENTE (n = 256 => 32K comparaciones por movimiento: una
        // vez cada varios segundos, 0,1 ms: irrelevante al lado del re-horneado que dispara).
        Integer[] order = new Integer[SLOTS];
        for (int i = 0; i < SLOTS; i++) {
            order[i] = i;
        }
        for (int i = 0; i < SLOTS; i++) {
            int best = i;
            int bestD = -1;
            for (int j = i; j < SLOTS; j++) {
                int s = order[j];
                int x = s % BOX_X;
                int rest = s / BOX_X;
                int z = rest % BOX_Z;
                int y = rest / BOX_Z;
                int dx = x - cx;
                int dy = y - cy;
                int dz = z - cz;
                int d = dx * dx + dy * dy + dz * dz;
                if (d > bestD) {
                    bestD = d;
                    best = j;
                }
            }
            Integer tmp = order[i];
            order[i] = order[best];
            order[best] = tmp;
        }
        synchronized (DIRTY_LOCK) {
            queueCount = 0;
            for (int i = 0; i < SLOTS; i++) {
                DIRTY[i] = false;
            }
            // Del mas lejos al mas cerca => el LIFO saca primero lo mas cerca del jugador.
            for (int i = 0; i < SLOTS; i++) {
                pushDirty(order[i]);
            }
        }
    }

    private static void pushDirty(int slot) {
        synchronized (DIRTY_LOCK) {
            if (!DIRTY[slot]) {
                DIRTY[slot] = true;
                QUEUE[queueCount++] = slot;
            }
        }
    }

    /** Secciones pendientes de hornear (telemetria: sin esto, "no hay luz" y "no se horneo" se ven
     * IDENTICO desde afuera). */
    public static int pending() {
        synchronized (DIRTY_LOCK) {
            return queueCount;
        }
    }

    private static boolean ensureImage() {
        if (image != null) {
            return true;
        }
        // SAMPLED (lo lee el fragment) | STORAGE (lo escribe el compute). La `usage` va en la
        // IMAGEN, no en el view: por eso alcanza con `getImageView()` para el storage image, sin
        // `setLevelViews` (eso es para imagenes con mips, y esta no tiene).
        image = VulkanImage.builder(ATLAS_W, ATLAS_H)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                // Textura ENTERA: el filtrado lineal es invalido, y ademas el atlas lo haria sangrar
                // entre tiles vecinos (que son otra zona del mundo).
                .setLinearFiltering(false)
                .setClamp(false)
                .createVulkanImage();
        Initializer.LOGGER.info("[OrganelliumField] campo {}x{} ({}) listo: {} muestras, {} B, slot {}",
                ATLAS_W, ATLAS_H, "R8G8B8A8_UINT", TOTAL_SAMPLES, BYTES, SLOT);
        return true;
    }

    /** El MappedBuffer del origen. Lo resuelve `Uniforms` por NOMBRE al construir el pipeline. */
    public static MappedBuffer org() {
        return ORG;
    }

    /**
     * Publica el origen de la caja (en BLOQUES, relativo a la camara) + el flag de habilitado.
     *
     * <p>La conversion a relativo-a-camara se hace ACA y no en el shader porque {@code worldPos} del
     * fragment ya es relativo a la camara: restar el origen de mundo en la CPU es una resta por frame, y
     * hacerlo en el shader exigiria pasar tambien la posicion de la camara (mismo criterio que
     * {@link VoxelOccupancyTexture#setOrigin}).
     */
    public static void setOrigin(double originBlockX, double originBlockY, double originBlockZ,
                                 double camX, double camY, double camZ, boolean enabled) {
        // OJO: `MappedBuffer.putFloat(idx, f)` toma `idx` como OFFSET EN BYTES (hace
        // `UNSAFE.putFloat(ptr + idx, f)`), NO como indice de float. Con 0/1/2/3 las escrituras 2..4
        // quedan DESALINEADAS y se pisan entre si => el vec4 queda con basura.
        //
        // MEDIDO (2026-10-19, costo 3 corridas): este era el bug que dejaba el CAMPO INVISIBLE y las
        // SOMBRAS DEL DDA apagadas -- el origen llegaba como denormales (1.42e-38) => `local` caia
        // fuera de la caja => `orgField` devolvia 0 SIEMPRE y `orgSolid` devolvia false SIEMPRE ("sin
        // dato = no ocluye"). El sintoma era "no hay luz" y "no hay sombras", los DOS sin ningun error.
        // Y el log lo tapaba: la unica pista estaba en el VALOR (que nadie miraba) porque el formato
        // del log se veia perfecto. => Todo `putFloat` de un vec4 en este arbol va 0, 4, 8, 12.
        ORG.putFloat(0, (float) (originBlockX - camX));
        ORG.putFloat(4, (float) (originBlockY - camY));
        ORG.putFloat(8, (float) (originBlockZ - camZ));
        // w: 0 = sin dato, 1 = normal, 2 = MODO DEBUG (el fragment pinta el campo crudo). Ver DEBUG.
        ORG.putFloat(12, DEBUG ? 2.0f : (enabled ? 1.0f : 0.0f));
        if (originLogs < 30) {
            // Se loguea cuando CAMBIA (no por frame): el valor tiene que ser verificable en el momento
            // de la foto, no solo en el primer frame (donde la camara todavia puede no estar lista).
            int qx = (int) Math.floor(originBlockX - camX);
            int qy = (int) Math.floor(originBlockY - camY);
            int qz = (int) Math.floor(originBlockZ - camZ);
            if (qx != lastLoggedX || qy != lastLoggedY || qz != lastLoggedZ) {
                originLogs++;
                lastLoggedX = qx;
                lastLoggedY = qy;
                lastLoggedZ = qz;
                Initializer.LOGGER.info("[OrganelliumField] u_OrgField = ({}, {}, {}) w={} "
                                + "(origen de mundo ({}, {}, {}) menos camara ({}, {}, {}))",
                        ORG.getFloat(0), ORG.getFloat(4), ORG.getFloat(8), ORG.getFloat(12),
                        originBlockX, originBlockY, originBlockZ, camX, camY, camZ);
            }
        }
    }

    private static boolean ensurePipeline() {
        if (bakePipeline != null) {
            return true;
        }
        if (pipelineFailed) {
            return false;
        }
        if (SLOTS != 256) {
            // El shader hardcodea SLOTS = 256. Si la caja cambia hay que cambiarlo en los DOS lados;
            // fallar fuerte y temprano es mejor que escribir fuera de rango en silencio.
            throw new IllegalStateException("SLOTS=" + SLOTS + " pero field_bake.csh hardcodea 256");
        }
        bakePipeline = new ComputePipeline("basic/field_bake/field_bake",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER,
                        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER}, PUSH_SIZE);
        return true;
    }

    private static void bake(VkCommandBuffer cb, int range) {
        if (pending() == 0) {
            bakesSkippedFrames++;
            return;
        }
        try (MemoryStack stack = stackPush()) {
            // [DELTA] C2-fix (2026-10-19): LA IMAGEN VUELVE A GENERAL ANTES DE ESCRIBIRLA.
            //
            // MEDIDO (costo 2 corridas, y es el ultimo eslabon del "el campo no se ve"): el vendor
            // transiciona la imagen a SHADER_READ_ONLY_OPTIMAL al BINDEARLA como sampler
            // (`Pipeline.DescriptorSets.needsUpdate` -> `image.readOnlyLayout()`). Un `imageStore`
            // sobre una imagen en ese layout es INVALIDO: la escritura se DESCARTA EN SILENCIO y el
            // campo queda CONGELADO en el estado de los primeros frames (antes de que existiera
            // ninguna antorcha de la escena) => pantalla negra, cero errores, y la sonda OK (porque
            // compara el contenido viejo contra la referencia vieja).
            // El ciclo correcto es GENERAL (compute escribe) <-> SHADER_READ_ONLY (fragment lee), y el
            // `currentLayout` del vendor se mantiene en sincronia porque `transitionLayout` lo asigna.
            VulkanImage.transitionLayout(stack, cb, image, 0,
                    image.getCurrentLayout(), VK_IMAGE_LAYOUT_GENERAL,
                    VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
                    VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT);
            layoutReady = true;

            // [DELTA] C1c: LA BARRERA QUE L1 YA PAGO. Los DOS SSBO (emisores + grilla de ocupacion) se
            // suben por TRANSFERENCIA (vkCmdCopyBuffer) y este compute los LEE. Sin barrera, la GPU lee
            // CEROS: no es un detalle de rendimiento, es requisito de Vulkan, y su ausencia se ve como
            // "no hay luz" o "no hay sombras", nunca como error (medido en L1: gpu=(sum=0,...) con el
            // dato a un memcpy de distancia).
            StorageBuffer emitterBuffer = SectionEmitters.buffer();
            StorageBuffer occupancyBuffer = VoxelOccupancyBuffer.buffer();
            VkBufferMemoryBarrier.Buffer inBarrier = VkBufferMemoryBarrier.calloc(2, stack);
            fillBarrier(inBarrier.get(0), emitterBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            fillBarrier(inBarrier.get(1), occupancyBuffer.getId(), 0L, VK_WHOLE_SIZE,
                    VK_ACCESS_TRANSFER_WRITE_BIT, VK_ACCESS_SHADER_READ_BIT);
            vkCmdPipelineBarrier(cb, VK_PIPELINE_STAGE_TRANSFER_BIT,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, inBarrier, null);

            bakePipeline.bind(cb);
            // [DELTA] 2026-10-19: PRESUPUESTO ADAPTATIVO. Cuando la caja se movio hay 256 secciones
            // sucias; a 8 por frame el areaVisible tardaba 0,53 s en corregirse. Con la cola ORDENADA
            // POR CERCANIA (markDirtyAll) lo que el jugador esta mirando ya esta bien en los primeros
            // frames; el resto se rellena en segundo plano. Se sube el presupuesto a 2x SOLO con la
            // cola larga (tormenta) y se vuelve al normal cuando se vacia: el trabajo TOTAL es el mismo
            // (solo se reparte en menos frames), asi que el costo promedio no sube.
            int budget = BAKES_PER_FRAME;
            if (pending() > BAKES_PER_FRAME * 4) {
                budget = BAKES_PER_FRAME * 2;
            }
            for (int i = 0; i < budget; i++) {
                int slot;
                synchronized (DIRTY_LOCK) {
                    if (queueCount == 0) {
                        break;
                    }
                    // La cola se consume del FONDO: si una seccion se vuelve a marcar mientras se
                    // hornea, entra de nuevo y se re-hornea (no se pierde).
                    slot = QUEUE[--queueCount];
                    DIRTY[slot] = false;
                }

                // [DELTA] C3: UN dispatch = UNA seccion (512 muestras / 64 hilos = 8 iteraciones).
                // El `slot` y el `range` van en un push constant: asi el mismo pipeline sirve para
                // cualquier seccion sin tocar descriptores ni buffers auxiliares.
                PUSH.clear();
                PUSH.putInt(slot);
                PUSH.putInt(range);
                PUSH.flip();
                bakePipeline.pushConstants(cb, PUSH);

                bakePipeline.bindResources(cb,
                        new ComputePipeline.StorageImageResource(image.getImageView()),
                        new ComputePipeline.BufferResource(emitterBuffer.getId(), 0, VK_WHOLE_SIZE),
                        new ComputePipeline.BufferResource(occupancyBuffer.getId(), 0, VK_WHOLE_SIZE));
                bakePipeline.dispatch(cb, 1, 1, 1);
                bakesTotal++;
            }

            // OJO: NO se deja la imagen lista para el fragment aca. La deja `publishToShaders`, que
            // corre DESPUES de la sonda del campo -- la sonda tambien es un compute y necesita la
            // imagen en GENERAL (su descriptor de storage image lo exige).
            bakes++;
        }
    }

    /**
     * Deja la imagen en el layout que el FRAGMENT espera ({@code SHADER_READ_ONLY_OPTIMAL}) y con la
     * escritura del horneado visible. La llama el feed por frame DESPUES de la sonda.
     *
     * <p>Se hace aca y no dentro de {@link #bake} porque entre los dos corre la sonda del campo, que es
     * otro COMPUTE que la lee como storage image (y eso exige GENERAL).
     */
    public static void publishToShaders(VkCommandBuffer cb) {
        if (!ENABLED || cb == null || image == null) {
            return;
        }
        try (MemoryStack stack = stackPush()) {
            VulkanImage.transitionLayout(stack, cb, image, 0,
                    image.getCurrentLayout(), VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
                    VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, VK_ACCESS_SHADER_WRITE_BIT,
                    VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT | VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                    VK_ACCESS_SHADER_READ_BIT);
        }
    }

    /** Estructura de barrera de buffer: misma forma que usa el vendor en LodCulling.fillBufferBarrier. */
    private static void fillBarrier(VkBufferMemoryBarrier barrier, long buffer, long offset, long size,
                                    int srcAccess, int dstAccess) {
        barrier.sType$Default();
        barrier.srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        barrier.buffer(buffer);
        barrier.offset(offset);
        barrier.size(size);
        barrier.srcAccessMask(srcAccess);
        barrier.dstAccessMask(dstAccess);
    }

    /**
     * EL MARCH DE OCLUSION, en enteros. ESPEJO EXACTO de {@code occluded} del {@code field_bake.csh}.
     *
     * <p>Con floats la sonda compararia con TOLERANCIA, y una tolerancia esconde el bug que hay que
     * encontrar (leccion #3 de L1). Con enteros es exacto.
     *
     * <p>Los extremos NO se muestrean: arranca a 1 bloque del origen y termina a 1 del destino, asi un
     * bloque solido no se sombrea a si mismo.
     */
    private static boolean occluded(int ax, int ay, int az, int bx, int by, int bz) {
        int dx = bx - ax;
        int dy = by - ay;
        int dz = bz - az;
        int adx = Math.abs(dx);
        int ady = Math.abs(dy);
        int adz = Math.abs(dz);
        int steps = Math.max(adx, Math.max(ady, adz));
        if (steps <= 1) {
            return false;
        }
        int px = ax;
        int py = ay;
        int pz = az;
        int sx = Integer.signum(dx);
        int sy = Integer.signum(dy);
        int sz = Integer.signum(dz);
        int accx = 0;
        int accy = 0;
        int accz = 0;
        for (int i = 1; i < steps; i++) {
            accx += adx;
            accy += ady;
            accz += adz;
            if (accx >= steps) {
                px += sx;
                accx -= steps;
            }
            if (accy >= steps) {
                py += sy;
                accy -= steps;
            }
            if (accz >= steps) {
                pz += sz;
                accz -= steps;
            }
            if (VoxelOccupancyBuffer.solidRel(px, py, pz)) {
                return true;
            }
        }
        return false;
    }

    /**
     * LA REFERENCIA DE CPU del horneado: la MISMA formula que {@code field_bake.csh}, en enteros.
     *
     * <p>El checksum no agrupa igual que el shader (el shader suma de a 64 texeles por grupo y despues
     * se suman los grupos), y esta bien: la suma en {@code uint} es conmutativa y asociativa modulo
     * 2^32, asi que el resultado es el mismo numero. Lo que NO se puede cambiar es la aritmetica.
     */
    public static long[] referenceChecksum() {
        int range = range();
        int nb = halo();
        int den = 15 * range * range;
        int sum32 = 0;
        long bits = 0L;
        long nonZero = 0L;
        for (int slot = 0; slot < SLOTS; slot++) {
            int sx = slot % BOX_X;
            int rest = slot / BOX_X;
            int sz = rest % BOX_Z;
            int sy = rest / BOX_Z;
            for (int s = 0; s < SAMPLES_PER_SECTION; s++) {
                int lx = s & 7;
                int lz = (s >> 3) & 7;
                int ly = (s >> 6) & 7;
                int bx = sx * 16 + lx * 2;
                int by = sy * 16 + ly * 2;
                int bz = sz * 16 + lz * 2;

                // ESPEJO EXACTO de field_bake.csh: los (2nb+1)^3 vecinos, el mismo falloff entero, la
                // intensidad = MAXIMO y el color = promedio pesado por aporte. Cualquier diferencia aca
                // no es "un poco distinta": es un DESAJUSTE, y la sonda lo reporta como fallo.
                long sumW = 0L;
                long sumR = 0L;
                long sumG = 0L;
                long sumB = 0L;
                long maxW = 0L;
                for (int dy = -nb; dy <= nb; dy++) {
                    for (int dz = -nb; dz <= nb; dz++) {
                        for (int dx = -nb; dx <= nb; dx++) {
                            int nsx = sx + dx;
                            int nsy = sy + dy;
                            int nsz = sz + dz;
                            if (nsx < 0 || nsx >= BOX_X || nsy < 0 || nsy >= BOX_Y
                                    || nsz < 0 || nsz >= BOX_Z) {
                                continue;
                            }
                            int nslot = ((nsy * BOX_Z) + nsz) * BOX_X + nsx;
                            int count = Math.min(SectionEmitters.count(nslot),
                                    SectionEmitters.MAX_PER_SECTION);
                            for (int e = 0; e < count; e++) {
                                int u0 = SectionEmitters.packed(nslot, 1 + e * 2);
                                int u1 = SectionEmitters.packed(nslot, 2 + e * 2);
                                int ex = nsx * 16 + (u0 & 15);
                                int ey = nsy * 16 + ((u0 >> 4) & 15);
                                int ez = nsz * 16 + ((u0 >> 8) & 15);
                                int level = (u0 >> 12) & 15;
                                int dist = Math.abs(bx - ex) + Math.abs(by - ey) + Math.abs(bz - ez);
                                if (dist >= range) {
                                    continue;
                                }
                                // [DELTA] C3: el MISMO falloff entero del shader: (1 - d/R)^2 escalado
                                // por level/15 y llevado a 0..255.
                                int w = range - dist;
                                long i255 = (long) level * w * w * 255L / den;
                                if (i255 == 0L) {
                                    continue;
                                }
                                // [DELTA] C1b: ESPEJO del `occluded` del shader. Mismo walk por ejes,
                                // mismos enteros, mismos extremos NO muestreados.
                                if (occluded(bx, by, bz, ex, ey, ez)) {
                                    continue;
                                }
                                sumW += i255;
                                sumR += i255 * (u1 & 255);
                                sumG += i255 * ((u1 >> 8) & 255);
                                sumB += i255 * ((u1 >> 16) & 255);
                                maxW = Math.max(maxW, i255);
                            }
                        }
                    }
                }

                int r = 0;
                int g = 0;
                int b = 0;
                if (sumW > 0) {
                    r = (int) ((maxW * (sumR / sumW)) / 255L);
                    g = (int) ((maxW * (sumG / sumW)) / 255L);
                    b = (int) ((maxW * (sumB / sumW)) / 255L);
                }
                int packed = r | (g << 8) | (b << 16);
                sum32 += packed;
                bits += Integer.bitCount(packed);
                if (packed != 0) {
                    nonZero++;
                }
            }
        }
        return new long[]{Integer.toUnsignedLong(sum32), bits, nonZero};
    }

    /** Grupos del dispatch de la sonda: un `uint` por cada uno de los 3 valores. */
    public static int probeGroups() {
        return (TEXELS + WORKGROUP - 1) / WORKGROUP;
    }

    public static String stats() {
        return "campo: atlas=" + ATLAS_W + "x" + ATLAS_H + " muestras=" + TOTAL_SAMPLES
                + " bytes=" + BYTES + " alcance=" + range() + " halo=" + halo()
                + " horneados=" + bakes + " seccionesHorneadas=" + bakesTotal
                + " pendientes=" + queueCount + " framesSinSucios=" + bakesSkippedFrames
                + " imagen=" + (image != null) + " layout=" + layoutReady
                // El conteo de emisores va ACA y no en otra traza: sin el, un mundo sin antorchas cerca
                // da texelesNoCero=0 y la sonda compara CERO CONTRA CERO => un gate trivialmente
                // verdadero, que es peor que no tener gate. (o_o)
                + " | " + SectionEmitters.stats();
    }
}
