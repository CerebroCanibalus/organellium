package net.vulkanmod.vulkan.texture;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.queue.Queue;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBindSparseInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkImageCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkMemoryType;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSparseImageMemoryBind;
import org.lwjgl.vulkan.VkSparseImageMemoryBindInfo;
import org.lwjgl.vulkan.VkSparseImageMemoryRequirements;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

/**
 * Imagen con RESIDENCIA DISPERSA: el espacio virtual del atlas no cuesta memoria; solo cuestan las
 * paginas fisicas que se ATAN. Uso: los atlas de LUMINA (plan `atlas-disperso.md`).
 *
 * <p>Contrato: varias paginas virtuales pueden atar a la MISMA pagina fisica (alias), que es lo que
 * hace barato el atlas: todos los tiles vacios comparten UNA pagina de ceros. Nunca se escribe una
 * pagina compartida: el que escribe pide antes una pagina PRIVADA (copy-on-write).</p>
 *
 * <p>Las paginas privadas salen del pool en BLOQUES de {@link #PAGINAS_POR_BLOQUE} paginas que se
 * reservan cuando hacen falta: el peor caso (todas privadas) iguala al atlas de hoy, nunca peor.</p>
 *
 * <p>Los binds se envian con {@code vkQueueBindSparse} a la MISMA cola que dibuja, asi que el orden
 * de la cola garantiza que un bind no pisa un uso anterior en vuelo (no hacen falta semaforos
 * mientras todo vaya por la cola de graficos).</p>
 */
public final class ImagenDispersa {

    /** Paginas por bloque de memoria del pool (16 x 64 KiB = 1 MB). */
    private static final int PAGINAS_POR_BLOQUE = 16;
    /** Marca de "esta pagina virtual ata a la pagina cero compartida". */
    private static final long CERO = -1L;

    private final VkDevice device;
    private final long image;
    private final int width;
    private final int height;
    private final int granularidadX;
    private final int granularidadY;
    private final int granularidadZ;
    private final int paginasX;
    private final int paginasY;
    private final long bytesPagina;
    private final int tipoMemoria;

    /** Una pagina fisica de ceros, atada a todas las paginas virtuales vacias. */
    private long memoriaCero;
    /** Bloques de memoria del pool (cada uno de PAGINAS_POR_BLOQUE paginas). */
    private final List<Long> bloques = new ArrayList<>();
    private final BitSet poolLibres = new BitSet();
    private int paginasEntregadas;

    /** Binds pendientes: {px, py, indice de pagina del pool (-1 = pagina cero)}. */
    private final List<long[]> pendientes = new ArrayList<>();

    /** Paginas privadas en uso (telemetria). */
    private int paginasPrivadas;

    private ImagenDispersa(VkDevice device, long image, int width, int height, int gx, int gy, int gz,
                           long bytesPagina, int tipoMemoria) {
        this.device = device;
        this.image = image;
        this.width = width;
        this.height = height;
        this.granularidadX = gx;
        this.granularidadY = gy;
        this.granularidadZ = gz;
        this.paginasX = (width + gx - 1) / gx;
        this.paginasY = (height + gy - 1) / gy;
        this.bytesPagina = bytesPagina;
        this.tipoMemoria = tipoMemoria;
    }

    /**
     * Crea una imagen dispersa de {@code width x height} y reserva la pagina cero.
     * Devuelve {@code null} (con su linea de log) si el driver no permite el binding por pagina.
     */
    public static ImagenDispersa crear(int width, int height, int format, int usage) {
        VkDevice device = DeviceManager.vkDevice;
        VkPhysicalDevice pd = DeviceManager.physicalDevice;
        if (device == null || pd == null) {
            return null;
        }
        try (MemoryStack stack = stackPush()) {
            // La cola que ata paginas tiene que soportar SPARSE_BINDING. Todo el trabajo del atlas
            // va por la cola de graficos, asi que se exige ahi (otra familia = otro diseno).
            int familia = Queue.getQueueFamilies().graphicsFamily;
            IntBuffer cuenta = stack.callocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, cuenta, null);
            VkQueueFamilyProperties.Buffer familias = VkQueueFamilyProperties.calloc(cuenta.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, cuenta, familias);
            if (familia < 0 || familia >= familias.capacity()
                    || (familias.get(familia).queueFlags() & VK_QUEUE_SPARSE_BINDING_BIT) == 0) {
                Initializer.LOGGER.info("[atlas] S1: la cola de graficos (familia {}) no soporta SPARSE_BINDING: no se puede", familia);
                return null;
            }

            VkImageCreateInfo info = VkImageCreateInfo.calloc(stack);
            info.sType(VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO);
            info.flags(VK_IMAGE_CREATE_SPARSE_BINDING_BIT | VK_IMAGE_CREATE_SPARSE_RESIDENCY_BIT);
            info.imageType(VK_IMAGE_TYPE_2D);
            info.format(format);
            info.extent().width(width).height(height).depth(1);
            info.mipLevels(1);
            info.arrayLayers(1);
            info.samples(VK_SAMPLE_COUNT_1_BIT);
            info.tiling(VK_IMAGE_TILING_OPTIMAL);
            info.usage(usage);
            info.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            info.initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);

            LongBuffer pImage = stack.mallocLong(1);
            int res = vkCreateImage(device, info, null, pImage);
            if (res != VK_SUCCESS) {
                Initializer.LOGGER.info("[atlas] S1: vkCreateImage dispersa fallo: {}", res);
                return null;
            }
            long image = pImage.get(0);

            // Requisitos del ASPECTO COLOR: granularidad (tamano de pagina) y mip tail. Si el mip
            // tail empieza en el mip 0, la imagen ENTERA es un bloque opaco: no hay binding por
            // pagina y la idea no aplica en este driver.
            IntBuffer nReq = stack.callocInt(1);
            vkGetImageSparseMemoryRequirements(device, image, nReq, null);
            VkSparseImageMemoryRequirements.Buffer reqs =
                    VkSparseImageMemoryRequirements.calloc(nReq.get(0), stack);
            vkGetImageSparseMemoryRequirements(device, image, nReq, reqs);
            VkSparseImageMemoryRequirements req = reqs.get(0);
            int mipTail = req.imageMipTailFirstLod();
            int gx = req.formatProperties().imageGranularity().width();
            int gy = req.formatProperties().imageGranularity().height();
            int gz = req.formatProperties().imageGranularity().depth();
            int flags = req.formatProperties().flags();

            if (mipTail == 0) {
                Initializer.LOGGER.info("[atlas] S1: mip tail desde el mip 0 (imagen entera opaca,"
                        + " {} B): SIN binding por pagina en este driver. Se destruye", req.imageMipTailSize());
                vkDestroyImage(device, image, null);
                return null;
            }

            VkMemoryRequirements mem = VkMemoryRequirements.calloc(stack);
            vkGetImageMemoryRequirements(device, image, mem);
            int tipo = -1;
            VkMemoryType.Buffer tipos = DeviceManager.memoryProperties.memoryTypes();
            for (int i = 0; i < tipos.capacity(); i++) {
                if ((mem.memoryTypeBits() & (1 << i)) != 0
                        && (tipos.get(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                    tipo = i;
                    break;
                }
            }
            if (tipo < 0) {
                Initializer.LOGGER.info("[atlas] S1: sin tipo de memoria LOCAL AL DEVICE para la imagen dispersa: se destruye");
                vkDestroyImage(device, image, null);
                return null;
            }
            long bytesPagina = (long) gx * gy * gz * 4;   // R8G8B8A8_UINT: 4 B por texel
            ImagenDispersa d = new ImagenDispersa(device, image, width, height, gx, gy, gz, bytesPagina, tipo);
            d.reservarCero(mem.memoryTypeBits());
            Initializer.LOGGER.info("[atlas] S1: imagen dispersa {}x{} lista: pagina={}x{}x{} ({} B)"
                            + " mipTail={} ({} B) flags=0x{} paginas={}x{}={} virtual={} MB tipo={}",
                    width, height, gx, gy, gz, bytesPagina, mipTail, req.imageMipTailSize(),
                    Integer.toHexString(flags), d.paginasX, d.paginasY, d.paginasX * d.paginasY,
                    (long) d.paginasX * d.paginasY * bytesPagina / (1024 * 1024), tipo);
            return d;
        }
    }

    /**
     * Reserva la pagina cero (visible al host para poder escribirla a ceros).
     *
     * <p>El tipo de memoria TIENE que estar entre los que la imagen admite
     * ({@code memoryTypeBits}): atar memoria incompatible es DEVICE_LOST en el primer uso
     * (medido). Y se pide HOST_COHERENT para que la escritura a ceros del host se vea sin
     * flush. (x_x)</p>
     */
    private void reservarCero(int memoryTypeBits) {
        try (MemoryStack stack = stackPush()) {
            int tipoCero = -1;
            int tipoCeroSinLocal = -1;
            int tipoCeroCualquiera = -1;
            VkMemoryType.Buffer tipos = DeviceManager.memoryProperties.memoryTypes();
            for (int i = 0; i < tipos.capacity(); i++) {
                if ((memoryTypeBits & (1 << i)) == 0) {
                    continue;
                }
                int f = tipos.get(i).propertyFlags();
                boolean host = (f & VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT) != 0;
                boolean cohe = (f & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) != 0;
                boolean local = (f & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0;
                if (host && cohe && local && tipoCero < 0) {
                    tipoCero = i;
                } else if (host && cohe && tipoCeroSinLocal < 0) {
                    tipoCeroSinLocal = i;
                } else if (host && tipoCeroCualquiera < 0) {
                    tipoCeroCualquiera = i;
                }
            }
            if (tipoCero < 0) {
                tipoCero = tipoCeroSinLocal >= 0 ? tipoCeroSinLocal : tipoCeroCualquiera;
            }
            if (tipoCero < 0) {
                throw new IllegalStateException("no hay tipo de memoria HOST_VISIBLE valido para la pagina cero");
            }
            VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack);
            ai.sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
            ai.allocationSize(bytesPagina).memoryTypeIndex(tipoCero);
            LongBuffer pMem = stack.mallocLong(1);
            if (vkAllocateMemory(device, ai, null, pMem) != VK_SUCCESS) {
                throw new IllegalStateException("vkAllocateMemory de la pagina cero fallo");
            }
            memoriaCero = pMem.get(0);
            // La memoria recien reservada NO esta a cero: se escribe a mano (es visible al host).
            var puntero = stack.mallocPointer(1);
            vkMapMemory(device, memoriaCero, 0, bytesPagina, 0, puntero);
            org.lwjgl.system.MemoryUtil.memSet(puntero.get(0), 0, bytesPagina);
            vkUnmapMemory(device, memoriaCero);
            if ((tipos.get(tipoCero).propertyFlags() & VK_MEMORY_PROPERTY_HOST_COHERENT_BIT) == 0) {
                Initializer.LOGGER.warn("[atlas] S1: la pagina cero cae en memoria NO coherente (tipo {}):"
                        + " la escritura a ceros del host puede no verse", tipoCero);
            }
        }
    }

    /** La memoria del bloque al que pertenece la pagina (se reserva al pedirla). */
    private long memoriaDe(int pagina) {
        int bloque = pagina / PAGINAS_POR_BLOQUE;
        while (bloques.size() <= bloque) {
            try (MemoryStack stack = stackPush()) {
                VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack);
                ai.sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
                ai.allocationSize(bytesPagina * PAGINAS_POR_BLOQUE).memoryTypeIndex(tipoMemoria);
                LongBuffer pMem = stack.mallocLong(1);
                if (vkAllocateMemory(device, ai, null, pMem) != VK_SUCCESS) {
                    throw new IllegalStateException("vkAllocateMemory de un bloque del pool disperso fallo");
                }
                bloques.add(pMem.get(0));
            }
        }
        return bloques.get(bloque);
    }

    /** Ata TODAS las paginas virtuales a la pagina cero (estado inicial del atlas). */
    public void atarTodoCero() {
        for (int py = 0; py < paginasY; py++) {
            for (int px = 0; px < paginasX; px++) {
                atarCero(px, py);
            }
        }
        enviar();
    }

    /** Encola atar una pagina virtual a la pagina cero compartida. */
    public void atarCero(int px, int py) {
        pendientes.add(new long[]{px, py, CERO});
    }

    /**
     * Pide una pagina PRIVADA del pool (copy-on-write). Devuelve su INDICE; el pool crece por
     * bloques cuando hace falta (nunca "no hay").
     */
    public int tomarPagina() {
        int idx = poolLibres.nextSetBit(0);
        if (idx >= 0) {
            poolLibres.clear(idx);
            paginasPrivadas++;
            return idx;
        }
        int nuevo = paginasEntregadas++;
        paginasPrivadas++;
        return nuevo;
    }

    /** Encola atar una pagina virtual a una pagina privada del pool. */
    public void atarPrivada(int px, int py, int pagina) {
        pendientes.add(new long[]{px, py, pagina});
    }

    /** Devuelve una pagina privada al pool. */
    public void devolverPagina(int pagina) {
        poolLibres.set(pagina);
        paginasPrivadas--;
    }

    /** Envia a la cola de graficos todos los binds pendientes (un vkQueueBindSparse). */
    public void enviar() {
        if (pendientes.isEmpty()) {
            return;
        }
        Queue graficos = DeviceManager.getGraphicsQueue();
        VkQueue cola = graficos.queue();
        try (MemoryStack stack = stackPush()) {
            // 2016 binds x sizeof(VkSparseImageMemoryBind) NO caben en el MemoryStack (64 KB por
            // defecto): medido como "OutOfMemoryError: Out of stack space" en el arranque. Al heap.
            VkSparseImageMemoryBind.Buffer binds = VkSparseImageMemoryBind.calloc(pendientes.size());
            try {
                for (int i = 0; i < pendientes.size(); i++) {
                    long[] p = pendientes.get(i);
                    int px = (int) p[0];
                    int py = (int) p[1];
                    int pagina = (int) p[2];
                    VkSparseImageMemoryBind b = binds.get(i);
                    b.subresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(0).arrayLayer(0);
                    b.offset().x(px * granularidadX).y(py * granularidadY).z(0);
                    // La ultima fila/columna de paginas puede salirse del atlas: se recorta al borde.
                    b.extent().width(Math.min(granularidadX, width - px * granularidadX))
                            .height(Math.min(granularidadY, height - py * granularidadY))
                            .depth(granularidadZ);
                    b.memory(pagina == CERO ? memoriaCero : memoriaDe(pagina));
                    b.memoryOffset(pagina == CERO ? 0
                            : (long) (pagina % PAGINAS_POR_BLOQUE) * bytesPagina);
                }
                VkSparseImageMemoryBindInfo.Buffer infos = VkSparseImageMemoryBindInfo.calloc(1, stack);
                infos.get(0).image(image).pBinds(binds);
                VkBindSparseInfo info = VkBindSparseInfo.calloc(stack);
                info.sType(VK_STRUCTURE_TYPE_BIND_SPARSE_INFO);
                info.pImageBinds(infos);
                // vkQueueBindSparse exige sincronizacion EXTERNA de la cola: el mismo monitor que
                // usa `Queue.submitCommands` (synchronized) serializa los dos envios. (o_-)
                synchronized (graficos) {
                    vkQueueBindSparse(cola, info, VK_NULL_HANDLE);
                }
            } finally {
                binds.free();
            }
        }
        pendientes.clear();
    }

    /** Espera a que la GPU termine y libera imagen y memoria. */
    public void cerrar() {
        vkDeviceWaitIdle(device);
        vkDestroyImage(device, image, null);
        for (long bloque : bloques) {
            vkFreeMemory(device, bloque, null);
        }
        bloques.clear();
        if (memoriaCero != 0) {
            vkFreeMemory(device, memoriaCero, null);
            memoriaCero = 0;
        }
    }

    public long image() {
        return image;
    }

    public int paginasX() {
        return paginasX;
    }

    public int paginasY() {
        return paginasY;
    }

    public long bytesPagina() {
        return bytesPagina;
    }

    public int granularidadX() {
        return granularidadX;
    }

    public int granularidadY() {
        return granularidadY;
    }

    /** Residente de verdad: pagina cero + bloques del pool reservados. */
    public long residenteBytes() {
        return bytesPagina + (long) bloques.size() * PAGINAS_POR_BLOQUE * bytesPagina;
    }
}
