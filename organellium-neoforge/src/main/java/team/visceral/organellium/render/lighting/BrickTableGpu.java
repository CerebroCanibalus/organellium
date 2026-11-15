// [DELTA] (2026-11-15) - Module: neoforge
//
// LA TABLA DE PAGINAS EN LA GPU (paso C1-b, la mitad que necesita corrida).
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
// andando por un mundo nuevo, y sobre todo una copia de 2 MB por frame en el hilo de render (eso SI
// se veria en `[perfil]`). Con regiones sueltas, 40 bytes por frame.
//
// EL CASO `todoSucio` (arranque, o entrar a un mundo con miles de secciones ya cacheadas): se sube la
// tabla entera UNA vez, con presupuesto. Es el mismo caso que ya existe con la subida del cache.
//
// INTERRUPTOR: `organellium.light.brick.enabled`, APAGADO por defecto. Mientras no haya corrida con el
// encendido y la medida de `terreno`, esto es plumbing que no se ejecuta (landmine 102).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.memory.StagingBuffer;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.texture.ImageUtil;
import net.vulkanmod.vulkan.texture.VTextureSelector;
import net.vulkanmod.vulkan.texture.VulkanImage;
import org.lwjgl.vulkan.VK10;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R32_UINT;
import static org.lwjgl.vulkan.VK10.VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL;

/**
 * [DELTA] (2026-11-15) La textura de la tabla de paginas de LUMINA DISPERSA y su subida por cambio.
 *
 * <p>Sin dependencias de Minecraft: solo Vulkan. El estado de que entrada esta donde es
 * {@link BrickPool}; el mapeo entrada -> texel es {@link BrickTable}. Esto es el transporte.</p>
 */
public final class BrickTableGpu {

    /** El slot del selector = el binding del `@Sampler` en `TerrainPipelineBase`. */
    public static final int SLOT = 11;

    /** El interruptor. APAGADO: hasta que haya corrida, este camino no se ejecuta. */
    public static final String FLAG = "organellium.light.brick.enabled";

    private static VulkanImage imagen;
    private static boolean roto;

    /** El lote de las entradas sucias: 256 x 4 bytes = 1 KB. Se reusa cada frame (cero basura). */
    private static ByteBuffer lote;
    private static final int[] IDX = new int[BrickPool.SUCIOS_MAX];
    private static final int[] TEXELES = new int[BrickPool.SUCIOS_MAX];

    /** El espejo del volcado completo (`todoSucio`): se reserva solo si llega a hacer falta. */
    private static int[] volcado;

    private static long subidas;
    private static long entradasSubidas;
    private static long volcados;
    private static long bytesSubidos;

    private BrickTableGpu() {
    }

    /** El interruptor, leido con el lector canonico (L72: `Boolean.getBoolean` no acepta "1"). (o_-) */
    public static boolean activo() {
        return OrganelliumFlags.getBoolean(FLAG, false);
    }

    /**
     * [DELTA] (2026-11-15) UN FRAME: subir lo que cambio y enlazar la tabla al slot 11.
     *
     * <p>Se llama desde `OrganelliumField` en el mismo sitio donde se enlazan el campo (6) y la sombra
     * (10), porque el rebind del vendor corre ANTES de cada dibujo del terreno: si no se vuelve a
     * enlazar cada frame, el slot se queda con el blanco del vendor.</p>
     *
     * <p>Todo va en un `try`: esto es un camino opt-in y un fallo aqui no puede tumbar el frame del
     * terreno (lo que funciona, el campo y la sombra, se queda funcionando). (o_-)</p>
     */
    public static void tick() {
        if (roto || !activo()) {
            return;
        }
        try {
            if (imagen == null) {
                crear();
            }
            int n = BrickPool.sucios(IDX);
            if (n > 0) {
                subirSucios(n);
                BrickPool.limpiarSucios();
            } else if (BrickPool.todoSucio()) {
                volcarTodo();
                BrickPool.limpiarSucios();
            }
            VTextureSelector.bindOwnedTexture(SLOT, imagen);
        } catch (Throwable t) {
            roto = true;
            Initializer.LOGGER.error("[bricks] la tabla de paginas se apaga: {}", t.toString(), t);
        }
    }

    /**
     * [DELTA] (2026-11-15) CREA la imagen y la llena de ENTRADA_VACIA.
     *
     * <p>Llenarla no es opcional: una imagen nueva trae basura, y una entrada con basura puede casar
     * con la etiqueta de una clave por casualidad => el vertice pediria un slot que no existe. Se llena
     * en UNA subida de 2 MB al arrancar, que es el unico momento en que 2 MB no importan.</p>
     */
    private static void crear() {
        // El `usage` por defecto del builder ya trae TRANSFER_DST | TRANSFER_SRC | SAMPLED: para leerla
        // en el vertice y para subirla basta. Sin STORAGE a proposito: si algun dia el horneado escribe
        // bricks en vez de en la tabla, se anade; declarar permisos que nadie usa es superficie gratis.
        imagen = VulkanImage.builder(BrickTable.ANCHO, BrickTable.ALTO)
                .setFormat(VK_FORMAT_R32_UINT)
                // Ni filtrado ni clamp: se lee con `texelFetch`, que ignora las dos cosas. Dejarlo
                // explicito evita que un cambio del sampler del vendor meta interpolacion en un indice.
                .setLinearFiltering(false)
                .setClamp(true)
                .createVulkanImage();

        ByteBuffer lleno = ByteBuffer.allocateDirect(BrickTable.BYTES).order(ByteOrder.LITTLE_ENDIAN);
        int vacia = BrickPool.ENTRADA_VACIA;
        for (int i = 0; i < BrickTable.TEXELES; i++) {
            lleno.putInt(vacia);
        }

        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            imagen.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        StagingBuffer staging = Vulkan.getStagingBuffer();
        staging.align(BrickTable.BYTES_POR_TEXEL);
        staging.copyBuffer(BrickTable.BYTES, lleno);
        ImageUtil.copyBufferToImageCmd(cb.getHandle(), staging.getId(), imagen.getId(), 0,
                BrickTable.ANCHO, BrickTable.ALTO, 0, 0, (int) staging.getOffset(),
                BrickTable.ANCHO, BrickTable.ALTO);
        // Este transiciona a SHADER_READ_ONLY y hace el submit (la barrera va dentro).
        imagen.readOnlyLayout();

        lote = ByteBuffer.allocateDirect(BrickPool.SUCIOS_MAX * BrickTable.BYTES_POR_TEXEL)
                .order(ByteOrder.LITTLE_ENDIAN);
        Initializer.LOGGER.info("[bricks] tabla {}x{} R32_UINT ({} MB) en el slot {}; pool={} bricks, "
                        + "{} MB de volumen",
                BrickTable.ANCHO, BrickTable.ALTO, BrickTable.BYTES / (1024 * 1024), SLOT,
                BrickPool.capacidad(), BrickPool.capacidad() * 2048 / (1024 * 1024));
    }

    /**
     * [DELTA] (2026-11-15) SUBE LAS ENTRADAS SUCIAS: UN comando, N regiones de 4 bytes.
     *
     * <p>El lote va CONTIGUO en el staging y las regiones apuntan a `base + k * 4`: si el orden de
     * `IDX` y el de `TEXELES` se separan, el brick de una seccion acaba en la entrada de otra (luz
     * equivocada, sin error). Por eso los dos se llenan en el MISMO bucle.</p>
     */
    private static void subirSucios(int n) {
        lote.clear();
        BrickTable.empaquetar(IDX, n, lote);
        for (int k = 0; k < n; k++) {
            TEXELES[k] = BrickTable.texelEmpaquetado(IDX[k]);
        }

        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            imagen.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        StagingBuffer staging = Vulkan.getStagingBuffer();
        staging.align(BrickTable.BYTES_POR_TEXEL);
        int bytes = n * BrickTable.BYTES_POR_TEXEL;
        staging.copyBuffer(bytes, lote);
        ImageUtil.copyBufferToImageCmdMulti(cb.getHandle(), staging.getId(), imagen.getId(),
                staging.getOffset(), TEXELES, n, BrickTable.BYTES_POR_TEXEL);
        imagen.readOnlyLayout();

        subidas++;
        entradasSubidas += n;
        bytesSubidos += bytes;
        if (subidas % 600 == 1) {
            Initializer.LOGGER.info("[bricks] subidas={} entradas={} ({} B) volcados={} ocupados={}/{}",
                    subidas, entradasSubidas, bytesSubidos, volcados, BrickPool.ocupados(),
                    BrickPool.capacidad());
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
        lote.clear();
        lote.limit(BrickTable.BYTES);
        BrickTable.volcarTodo(volcado, lote);
        lote.limit(BrickTable.BYTES);

        CommandPool.CommandBuffer cb = DeviceManager.getGraphicsQueue().getCommandBuffer();
        try (org.lwjgl.system.MemoryStack stack = stackPush()) {
            imagen.transitionImageLayout(stack, cb.getHandle(), VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL);
        }
        StagingBuffer staging = Vulkan.getStagingBuffer();
        staging.align(BrickTable.BYTES_POR_TEXEL);
        staging.copyBuffer(BrickTable.BYTES, lote);
        ImageUtil.copyBufferToImageCmd(cb.getHandle(), staging.getId(), imagen.getId(), 0,
                BrickTable.ANCHO, BrickTable.ALTO, 0, 0, (int) staging.getOffset(),
                BrickTable.ANCHO, BrickTable.ALTO);
        imagen.readOnlyLayout();

        volcados++;
        bytesSubidos += BrickTable.BYTES;
        Initializer.LOGGER.info("[bricks] volcado completo #{} ({} MB)", volcados,
                BrickTable.BYTES / (1024 * 1024));
    }

    /** La imagen (para la sonda y para la puerta). `null` si no se ha creado. (o_-) */
    public static VulkanImage imagen() {
        return imagen;
    }

    /** Telemetria de la subida: `subidas entradas bytes volcados`. (o_-) */
    public static String stats() {
        return "subidas=" + subidas + " entradas=" + entradasSubidas + " bytes=" + bytesSubidos
                + " volcados=" + volcados + (roto ? " ROTO" : "");
    }
}
