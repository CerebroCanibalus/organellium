// [DELTA] (2026-11-15) - Module: neoforge
//
// LA TABLA DE PAGINAS EN LA GPU (paso C1-b).
//
// QUE HACE: mantiene UNA textura `1024 x 512 R32_UINT` (2 MB) en el slot 11 del selector, que es el
// espejo de `BrickPool`. El vertice del terreno resuelve su brick con UNA lectura
// (`orgBrickLeer` en `include/organellium_brick.glsl`).
//
// QUE SUBE Y QUE NO (la pregunta del General, 2026-11-15): los BRICKS -la luz, 2 KB cada uno- los
// escribe el horneado con `imageStore` y NUNCA viajan por PCIe. Lo que sube es el INDICE: solo las
// entradas que cambiaron, 4 bytes cada una, en UN `vkCmdCopyBufferToImage` con N regiones
// (`ImageUtil.copyBufferToImageCmdMulti`). En regimen normal son ~10 entradas/s.
//
// POR QUE N REGIONES Y NO UN VOLCADO: subir los 2 MB cada vez que cambia una entrada serian ~120 MB/s
// andando por un mundo nuevo y, sobre todo, una copia de 2 MB por frame en el hilo de render (eso SI
// se veria en `[perfil]`). Con regiones sueltas, 40 bytes por frame.
//
// ================== LANDMINE 127: EL STAGING DEL VENDOR NO SE TOCA DESDE AQUI (2026-11-15) ==================
//
// El primer intento usaba `Vulkan.getStagingBuffer()` (lo que hace `VulkanImage.uploadSubTextureAsync`).
// **REVENTO EL CLIENTE EN EL PRIMER FRAME**, y el hs_err lo dice sin ambiguedad:
//
//     Java frames: LibCString.nmemcpy <- StagingBuffer.copyBuffer(int, ByteBuffer) <- BrickTableGpu.crear()
//     Problematic frame: C [lwjgl.dll+0x266ce]  (EXCEPTION_ACCESS_VIOLATION)
//
// Ese staging es UN buffer de 30 MB POR FRAME, COMPARTIDO con las subidas de chunks, con su `reset()`
// en `Renderer` y un `resizeBuffer` que reasigna y libera. Desde `RenderLevelStageEvent` su estado no
// es de fiar, y un `nmemcpy` contra el es memoria muerta: no hay excepcion de Java, se lleva el proceso.
// (Y el `try/catch` de `tick()` no lo caza: una violacion de acceso NO es una excepcion.)
//
// SOLUCION: buffer PROPIO, mapeado una vez, del tamano exacto de la tabla, en memoria HOST_VISIBLE +
// HOST_COHERENT. Es el patron de `ImageUtil.downloadTexture`. Ventajas que importan aqui: no comparte
// nada con el vendor, no hay `resize` (el tamano es fijo: 2 MB), no hay `nmemcpy` (se escribe con un
// `ByteBuffer` sobre la memoria mapeada, que es la MISMA que ve la GPU) y no hay sorpresas de ciclo de
// vida. Coste: 2 MB de RAM para siempre, que es exactamente lo que ya ocupa la tabla.
//
// INTERRUPTOR: `organellium.light.brick.enabled`, APAGADO por defecto.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.LongBuffer;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.MemoryManager;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.shader.ComputePipeline;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryUtil;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
import static org.lwjgl.vulkan.VK10.VK_DESCRIPTOR_TYPE_STORAGE_IMAGE;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R32_UINT;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_SAMPLED_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_USAGE_STORAGE_BIT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
import static org.lwjgl.vulkan.VK10.VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT;

/**
 * [DELTA] (2026-11-15) La textura de la tabla de paginas de LUMINA DISPERSA y su subida por cambio.
 *
 * <p>Sin dependencias de Minecraft: solo Vulkan. El estado de que entrada esta donde es
 * {@link BrickPool}; el mapeo entrada -> texel es {@link BrickTable}. Esto es el transporte.</p>
 */
public final class BrickTableGpu {

    /** El slot del selector = el binding del `@Sampler` en `TerrainPipelineBase`. */
    public static final int SLOT = 11;

    /** El interruptor. APAGADO por defecto. */
    public static final String FLAG = "organellium.light.brick.enabled";

    private static VulkanImage imagen;
    private static boolean roto;

    /** EL BUFFER PROPIO (landmine 127): 2 MB host-visibles, mapeados UNA vez. */
    private static long bufferId;
    private static long bufferMemoria;
    private static ByteBuffer cpu;

    private static final int[] IDX = new int[BrickPool.SUCIOS_MAX];
    private static final int[] TEXELES = new int[BrickPool.SUCIOS_MAX];

    /** El espejo del volcado completo (`todoSucio`): se reserva solo si llega a hacer falta. */
    private static int[] volcado;

    private static long subidas;
    private static long entradasSubidas;
    private static long volcados;
    private static long bytesSubidos;
    private static long lastLogNs;

    // ---- C2: el atlas de bricks y el repaso que lo llena (ver BrickAtlas / brick_pack.csh) ----
    private static VulkanImage brickAtlas;
    private static ComputePipeline packPipeline;
    /** 10 uints: tileX, tileY + los 8 slots. CONTRATO con `brick_pack.csh` (landmine 98). */
    private static final int PACK_PUSH_SIZE = 10 * Integer.BYTES;
    private static final ByteBuffer PACK_PUSH =
            ByteBuffer.allocateDirect(PACK_PUSH_SIZE).order(ByteOrder.nativeOrder());
    private static long paquetes;

    private BrickTableGpu() {
    }

    /** El interruptor, con el lector canonico (L72: `Boolean.getBoolean` no acepta "1"). (o_-) */
    public static boolean activo() {
        return OrganelliumFlags.getBoolean(FLAG, false);
    }

    /**
     * [DELTA] (2026-11-15) UN FRAME: subir lo que cambio y enlazar la tabla al slot 11.
     *
     * <p>Se llama desde `OrganelliumField` en el mismo sitio donde se enlazan el campo (6) y la sombra
     * (10): el rebind del vendor corre ANTES de cada dibujo del terreno, asi que el slot hay que
     * reponerlo cada frame o se queda con el blanco.</p>
     *
     * <p>OJO (landmine 127): este `try` protege de una excepcion de Java, NO de una violacion de acceso
     * en codigo nativo -esa se lleva el proceso y no pasa por aqui-. Por eso ademas el transporte es
     * nuestro y no comparte estado con el vendor. (o_-)</p>
     */
    public static void tick() {
        if (roto || !activo()) {
            return;
        }
        try {
            if (imagen == null) {
                crear();
            }
            // EL ORDEN IMPORTA (fallo cazado revisando, no en la corrida): `todoSucio` se comprueba
            // PRIMERO. Si se mira primero la lista, `n > 0` gana (la lista tiene sus 256) y el volcado
            // completo se descarta con `limpiarSucios()`: las entradas de mas alla de la 256 no llegarian
            // NUNCA a la GPU y esos bricks quedarian con la entrada vacia para siempre ("el pool tiene
            // bricks y el vertice no los encuentra", sin un solo error). Y el caso es el NORMAL al
            // entrar: un cambio de caja marca 256 secciones = 2048 bricks en un frame.
            if (BrickPool.todoSucio()) {
                volcarTodo();
                BrickPool.limpiarSucios();
            } else {
                int n = BrickPool.sucios(IDX);
                if (n > 0) {
                    subirSucios(n);
                    BrickPool.limpiarSucios();
                }
            }
            VTextureSelector.bindOwnedTexture(SLOT, imagen);
            // [DELTA] (2026-11-15) LA SERIE TEMPORAL. Sin esto, `subidas` solo se ve en la primera
            // subida y cada 600 => en una corrida de 60 s el total es invisible y "32 entradas" no se
            // distingue de "32 y luego 4000". `ocupados` es el numero que dice si el pool tiene el
            // tamano correcto: 256 secciones x 8 bricks = 2048 de 4096.
            long ahora = System.nanoTime();
            if (ahora - lastLogNs > 3_000_000_000L) {
                lastLogNs = ahora;
                Initializer.LOGGER.info("[bricks] {} ocupados={}/{} fueraDeVentana={}", stats(),
                        BrickPool.ocupados(), BrickPool.capacidad(), BrickPool.fueraDeVentana());
            }
        } catch (Throwable t) {
            roto = true;
            Initializer.LOGGER.error("[bricks] la tabla de paginas se apaga: {}", t.toString(), t);
        }
    }

    /**
     * [DELTA] (2026-11-15) CREA la imagen, el buffer propio, y llena la tabla de ENTRADA_VACIA.
     *
     * <p>Llenarla no es opcional: una imagen nueva trae BASURA, y una entrada con basura puede casar
     * con la etiqueta de una clave por casualidad => el vertice pediria un slot que no existe. Se paga
     * una subida de 2 MB, que es el unico momento en que 2 MB no importan.</p>
     */
    private static void crear() {
        // ANTES de nada: un pool sin nacer tiene capacidad 0 y `asignar` devuelve NO_HAY EN SILENCIO
        // (lo destapo la primera corrida: el log decia `pool=0 bricks`). (o_-)
        BrickPool.asegurar();
        // El `usage` por defecto del builder ya trae TRANSFER_DST | TRANSFER_SRC | SAMPLED: lector en el
        // vertice y destino de copia. Sin STORAGE a proposito (permisos que nadie usa = superficie gratis).
        imagen = VulkanImage.builder(BrickTable.ANCHO, BrickTable.ALTO)
                .setFormat(VK_FORMAT_R32_UINT)
                // `texelFetch` ignora filtrado y clamp, pero dejarlo explicito evita que un cambio del
                // sampler del vendor meta interpolacion en un INDICE.
                .setLinearFiltering(false)
                .setClamp(true)
                .createVulkanImage();

        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            LongBuffer pBuffer = stack.mallocLong(1);
            PointerBuffer pMemoria = stack.pointers(0L);
            MemoryManager.getInstance().createBuffer(BrickTable.BYTES,
                    VK_BUFFER_USAGE_TRANSFER_SRC_BIT,
                    VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
                    pBuffer, pMemoria);
            bufferId = pBuffer.get(0);
            bufferMemoria = pMemoria.get(0);
        }
        // Mapeado PERSISTENTE y un `ByteBuffer` encima: escribir aqui es escribir la memoria que lee la
        // GPU, sin `nmemcpy` (landmine 127).
        PointerBuffer mapa = MemoryManager.getInstance().Map(bufferMemoria);
        cpu = MemoryUtil.memByteBuffer(mapa.get(0), BrickTable.BYTES).order(ByteOrder.LITTLE_ENDIAN);

        int vacia = BrickPool.ENTRADA_VACIA;
        for (int i = 0; i < BrickTable.TEXELES; i++) {
            cpu.putInt(i * BrickTable.BYTES_POR_TEXEL, vacia);
        }

        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            imagen.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        ImageUtil.copyBufferToImageCmd(cb.getHandle(), bufferId, imagen.getId(), 0,
                BrickTable.ANCHO, BrickTable.ALTO, 0, 0, 0,
                BrickTable.ANCHO, BrickTable.ALTO);
        // Este transiciona a SHADER_READ_ONLY y hace el submit (la barrera va dentro).
        imagen.readOnlyLayout();

        Initializer.LOGGER.info("[bricks] tabla {}x{} R32_UINT ({} MB) en el slot {}; pool={} bricks, "
                        + "{} MB de volumen; buffer propio mapeado (2 MB)",
                BrickTable.ANCHO, BrickTable.ALTO, BrickTable.BYTES / (1024 * 1024), SLOT,
                BrickPool.capacidad(), BrickPool.capacidad() * 2048 / (1024 * 1024));

        // [DELTA] (2026-11-15) C2: EL ATLAS DE BRICKS (8 MB) y el compute que lo llena desde el tile
        // horneado. `SAMPLED` para que el vertice pueda leerlo el dia que se encienda la consulta,
        // `STORAGE` porque lo escribe un compute.
        brickAtlas = VulkanImage.builder(BrickAtlas.ANCHO, BrickAtlas.ALTO)
                .setFormat(VK_FORMAT_R8G8B8A8_UINT)
                .setUsage(VK_IMAGE_USAGE_SAMPLED_BIT | VK_IMAGE_USAGE_STORAGE_BIT)
                .setLinearFiltering(false)
                .setClamp(true)
                .createVulkanImage();
        // Dos storage images: el tile horneado (lee) y el atlas de bricks (escribe). El push constant son
        // 10 uints; si no mide exacto, el pipeline NO se crea (landmine 98) y el `catch` de `tick` lo
        // cuenta.
        packPipeline = new ComputePipeline("basic/brick_pack/brick_pack",
                new int[]{VK_DESCRIPTOR_TYPE_STORAGE_IMAGE, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE},
                PACK_PUSH_SIZE);
        Initializer.LOGGER.info("[bricks] atlas de bricks {}x{} ({} MB, {} bricks de {}^3)",
                BrickAtlas.ANCHO, BrickAtlas.ALTO, BrickAtlas.BYTES / (1024 * 1024),
                BrickPool.MAX_SLOTS, BrickAtlas.LADO);
    }

    /**
     * [DELTA] (2026-11-15) SUBE LAS ENTRADAS SUCIAS: UN comando, N regiones de 4 bytes.
     *
     * <p>El lote va CONTIGUO en el buffer (posiciones 0, 4, 8...) y las regiones apuntan a `k * 4`: si
     * el orden de `IDX` y el de `TEXELES` se separan, el brick de una seccion acaba en la entrada de
     * otra (luz equivocada, sin error). Por eso los dos se llenan en el MISMO bucle.</p>
     */
    private static void subirSucios(int n) {
        cpu.clear();
        BrickTable.empaquetar(IDX, n, cpu);
        for (int k = 0; k < n; k++) {
            TEXELES[k] = BrickTable.texelEmpaquetado(IDX[k]);
        }

        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            imagen.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        int bytes = n * BrickTable.BYTES_POR_TEXEL;
        ImageUtil.copyBufferToImageCmdMulti(cb.getHandle(), bufferId, imagen.getId(),
                0L, TEXELES, n, BrickTable.BYTES_POR_TEXEL);
        imagen.readOnlyLayout();

        subidas++;
        entradasSubidas += n;
        bytesSubidos += bytes;
        if (subidas == 1 || subidas % 600 == 0) {
            Initializer.LOGGER.info("[bricks] subidas={} entradas={} ({} B) volcados={} ocupados={}/{} "
                            + "fueraDeVentana={}",
                    subidas, entradasSubidas, bytesSubidos, volcados, BrickPool.ocupados(),
                    BrickPool.capacidad(), BrickPool.fueraDeVentana());
        }
    }

    /**
     * [DELTA] (2026-11-15) EL VOLCADO COMPLETO: el caso `todoSucio` (mas de 256 entradas en un frame:
     * el arranque o entrar a un mundo con el cache lleno). Dos megabytes, UNA vez.
     */
    private static void volcarTodo() {
        if (volcado == null) {
            volcado = new int[BrickPool.ENTRADAS];
        }
        BrickPool.volcarA(volcado);
        cpu.clear();
        BrickTable.volcarTodo(volcado, cpu);

        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            imagen.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        ImageUtil.copyBufferToImageCmd(cb.getHandle(), bufferId, imagen.getId(), 0,
                BrickTable.ANCHO, BrickTable.ALTO, 0, 0, 0,
                BrickTable.ANCHO, BrickTable.ALTO);
        imagen.readOnlyLayout();

        volcados++;
        bytesSubidos += BrickTable.BYTES;
        Initializer.LOGGER.info("[bricks] volcado completo #{} ({} MB)", volcados,
                BrickTable.BYTES / (1024 * 1024));
    }

    /** La imagen (para la sonda). `null` si no se ha creado. (o_-) */
    public static VulkanImage imagen() {
        return imagen;
    }

    /**
     * [DELTA] (2026-11-15) C2: REPARTE EL TILE HORNEADO DE UNA SECCION EN SUS 8 BRICKS.
     *
     * <p>Se llama desde `OrganelliumField.bake()` justo despues del dispatch del horneado, con la misma
     * `cb`: el kernel lee `campoA` (que el horneado acaba de escribir) y escribe en el atlas de bricks.
     * Sin barrera entre los dos, igual que el splat lee `fieldA` sin barrera: es el patron que ya usa este
     * camino (los `dispatch` no insertan barreras, `ComputePipeline.dispatch` es un `vkCmdDispatch` y
     * nada mas).</p>
     *
     * <p>Los 8 slots salen de {@link BrickPool}: si la seccion no tiene ningun brick (fuera de ventana)
     * no se despacha nada. Los que falten van como `0xFFFFFFFF` y el kernel los descarta.</p>
     */
    public static void empaquetar(org.lwjgl.vulkan.VkCommandBuffer cb, VulkanImage campoA,
                                  int tileX, int tileY, int sx, int sy, int sz) {
        if (packPipeline == null || brickAtlas == null || roto) {
            return;
        }
        int hay = 0;
        for (int b = 0; b < 8; b++) {
            int bx = sx * 2 + (b & 1);
            int by = sy * 2 + ((b >> 1) & 1);
            int bz = sz * 2 + ((b >> 2) & 1);
            int clave = BrickPool.claveDe(bx, by, bz);
            int slot = clave < 0 ? BrickPool.NO_HAY : BrickPool.obtener(clave);
            TEXELES[b] = slot;                 // reuso del array: aqui guarda slots, no texeles
            if (slot >= 0) {
                hay++;
            }
        }
        if (hay == 0) {
            return;
        }
        PACK_PUSH.clear();
        PACK_PUSH.putInt(tileX);
        PACK_PUSH.putInt(tileY);
        for (int b = 0; b < 8; b++) {
            PACK_PUSH.putInt(TEXELES[b] < 0 ? -1 : TEXELES[b]);
        }
        PACK_PUSH.flip();
        packPipeline.bind(cb);
        packPipeline.pushConstants(cb, PACK_PUSH);
        packPipeline.bindResources(cb,
                new ComputePipeline.StorageImageResource(campoA.getImageView()),
                new ComputePipeline.StorageImageResource(brickAtlas.getImageView()));
        // 8 bricks x 512 muestras = 4096 / 64 hilos = 64 grupos.
        packPipeline.dispatch(cb, 64, 1, 1);
        paquetes++;
    }

    /** Telemetria de la subida. (o_-) */
    public static String stats() {
        return "subidas=" + subidas + " entradas=" + entradasSubidas + " bytes=" + bytesSubidos
                + " volcados=" + volcados + " paquetes=" + paquetes + (roto ? " ROTO" : "");
    }
}
