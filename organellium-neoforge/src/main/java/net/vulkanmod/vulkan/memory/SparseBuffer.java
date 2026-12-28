// [DELTA] TAMIZ T3 (2026-12-25): ARENA DE PAGINAS DISPERSAS (1 MB) PARA `AreaBuffer`.
//
// POR QUE (plan `tamiz.md` §5.4): `AreaBuffer` crecia reallocando el VkBuffer entero y copiando
// todo lo vivo (`[arena] realloc=2 copiado_mb=130 peor_mb=128` en los humos). Con un buffer
// disperso el espacio VIRTUAL se reserva una vez y las paginas fisicas (1 MB) se atan segun se
// piden: crecer es atar paginas nuevas, sin copiar ni cambiar de VkBuffer (los ids/descriptores
// siguen valiendo). Mismo patron que `ImagenDispersa`/`ResidenciaAtlas` del atlas de LUMINA.
//
// SINCRONIZACION: las paginas nuevas se atan con `vkQueueBindSparse` en la cola de GRAFICOS
// (la de TRANSFER no suele tener SPARSE_BINDING) y se espera un fence de ESA operacion antes de
// devolver el control: la subida se hace despues al carril de transfer, y asi la pagina esta
// atada y visible antes de cualquier copia. Solo se atan rangos NUEVOS (nunca se re-ata ni se
// desata lo que ya se uso), asi que no hay carrera con frames en vuelo. (o_-)
package net.vulkanmod.vulkan.memory;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import net.vulkanmod.vulkan.queue.Queue;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkBindSparseInfo;
import org.lwjgl.vulkan.VkBufferCreateInfo;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkFenceCreateInfo;
import org.lwjgl.vulkan.VkMemoryAllocateInfo;
import org.lwjgl.vulkan.VkMemoryRequirements;
import org.lwjgl.vulkan.VkMemoryType;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkQueue;
import org.lwjgl.vulkan.VkQueueFamilyProperties;
import org.lwjgl.vulkan.VkSparseBufferMemoryBindInfo;
import org.lwjgl.vulkan.VkSparseMemoryBind;

import java.nio.IntBuffer;
import java.nio.LongBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.lwjgl.system.MemoryStack.stackPush;
import static org.lwjgl.vulkan.VK10.*;

public final class SparseBuffer extends Buffer {

    /** Tamano de pagina fisica (el plan pide 1 MB). (o_-) */
    public static final int PAGE_BYTES = 1024 * 1024;
    /** Paginas por bloque de `vkAllocateMemory` (16 MB). (o_-) */
    private static final int PAGINAS_POR_BLOQUE = 16;

    private static final AtomicLong CRECIMIENTOS = new AtomicLong();
    private static final AtomicLong PAGINAS_ATADAS = new AtomicLong();
    private static final AtomicLong PAGINAS_TOTAL = new AtomicLong();

    private static volatile int estadoSoporte = -1;

    private final VkDevice device;
    private final int pageBytes;
    private final int tipoMemoria;
    private final int capacidadPaginas;
    private final List<Long> bloques = new ArrayList<>();
    private int paginasAtadas;
    private boolean liberado;

    private SparseBuffer(VkDevice device, long id, int pageBytes, int tipoMemoria,
                         int capacidadPaginas, int virtualBytes, int usage) {
        super(usage, MemoryTypes.GPU_MEM);
        this.device = device;
        this.id = id;
        this.allocation = 0L;
        this.bufferSize = virtualBytes;
        this.pageBytes = pageBytes;
        this.tipoMemoria = tipoMemoria;
        this.capacidadPaginas = capacidadPaginas;
    }

    /** Resumen para la sonda `[arena]` (o null si no hubo binds). (o_-) */
    public static String consumirResumen() {
        long crece = CRECIMIENTOS.getAndSet(0L);
        long paginas = PAGINAS_ATADAS.getAndSet(0L);
        if (crece == 0L && paginas == 0L) {
            return null;
        }
        return String.format(java.util.Locale.ROOT,
                "sparse crece=%d paginas=%d ligadas_mb=%.1f total_mb=%.1f",
                crece, paginas, (paginas * (double) PAGE_BYTES) / 1048576.0d,
                (PAGINAS_TOTAL.get() * (double) PAGE_BYTES) / 1048576.0d);
    }

    /** true si el flag esta ON, el device declara binding/residencia de buffer y la cola grafica acepta sparse. (o_-) */
    public static boolean soportado() {
        int e = estadoSoporte;
        if (e >= 0) {
            return e == 1;
        }
        boolean ok = calcularSoporte();
        estadoSoporte = ok ? 1 : 0;
        return ok;
    }

    private static boolean calcularSoporte() {
        if (!team.visceral.organellium.glue.config.OrganelliumFlags
                .getBoolean("organellium.mesher.tamiz.arena.sparse", true)) {
            Initializer.LOGGER.info("[arena] sparse OFF por flag organellium.mesher.tamiz.arena.sparse=false");
            return false;
        }
        if (DeviceManager.vkDevice == null || DeviceManager.physicalDevice == null
                || DeviceManager.device == null) {
            return false;
        }
        org.lwjgl.vulkan.VkPhysicalDeviceFeatures f =
                DeviceManager.device.availableFeatures.features();
        if (!f.sparseBinding() || !f.sparseResidencyBuffer()) {
            Initializer.LOGGER.info("[arena] sparse NO soportado: sparseBinding={} sparseResidencyBuffer={}",
                    f.sparseBinding(), f.sparseResidencyBuffer());
            return false;
        }
        try (MemoryStack stack = stackPush()) {
            VkPhysicalDevice pd = DeviceManager.physicalDevice;
            IntBuffer cuenta = stack.callocInt(1);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, cuenta, null);
            VkQueueFamilyProperties.Buffer familias =
                    VkQueueFamilyProperties.calloc(cuenta.get(0), stack);
            vkGetPhysicalDeviceQueueFamilyProperties(pd, cuenta, familias);
            int familia = Queue.getQueueFamilies().graphicsFamily;
            if (familia < 0 || familia >= familias.capacity()
                    || (familias.get(familia).queueFlags() & VK_QUEUE_SPARSE_BINDING_BIT) == 0) {
                Initializer.LOGGER.info("[arena] sparse NO soportado: la cola grafica (familia {}) no tiene SPARSE_BINDING",
                        familia);
                return false;
            }
            Initializer.LOGGER.info("[arena] sparse soporte: sparseBinding=true sparseResidencyBuffer=true"
                            + " maxStorageBufferRange={} cola={} pagina_mb={}",
                    DeviceManager.deviceProperties.limits().maxStorageBufferRange(), familia,
                    PAGE_BYTES / 1048576);
            return true;
        }
    }

    /**
     * Crea la arena dispersa para un `AreaBuffer`: `initialBytes` se atan ya (misma VRAM que antes)
     * y el tope virtual se calcula de `initialBytes` y del tipo de uso. Devuelve null si no cabe o
     * el driver no lo permite => `AreaBuffer` sigue con el camino de siempre. (o_-)
     */
    public static SparseBuffer crear(int initialBytes, int usageFlags, int initialExtraUsage) {
        return crear(initialBytes, usageFlags, initialExtraUsage, 0L);
    }

    /**
     * [DELTA] TAMIZ ARENA (2026-12-26): tope virtual de un buffer disperso: `max(64 MB, inicial*8)`,
     * al menos `virtualMinBytes`, como mucho 1024 MB y lo que admita `maxRangoStorage`; redondeado
     * a paginas. Extraido para poder testearlo sin GPU. (o_-)
     */
    public static long virtualDeseado(int initialBytes, long virtualMinBytes, long maxRangoStorage) {
        long deseado = Math.max(64L * PAGE_BYTES, (long) initialBytes * 8L);
        if (virtualMinBytes > deseado) {
            deseado = virtualMinBytes;
        }
        deseado = Math.min(deseado, 1024L * PAGE_BYTES);
        deseado = Math.min(deseado, maxRangoStorage);
        return (deseado / PAGE_BYTES) * PAGE_BYTES;
    }

    /**
     * [DELTA] TAMIZ ARENA (2026-12-26): los buffers compartidos del terreno piden un minimo virtual
     * propio: con `initialBytes*8` CUTOUT_MIPPED nacido en 32 MB se quedaba en 256 MB y a vista 12
     * pedia 304 MB -> `asegurarBytes` lanzaba, `MesherGpu` se DESACTIVABA y todo seguia por CPU.
     * La capacidad virtual de un buffer disperso no ata memoria: solo direcciones. (o_-)
     */
    public static SparseBuffer crear(int initialBytes, int usageFlags, int initialExtraUsage,
            long virtualMinBytes) {
        if (!soportado() || DeviceManager.vkDevice == null) {
            return null;
        }
        boolean storage = (initialExtraUsage & VK_BUFFER_USAGE_STORAGE_BUFFER_BIT) != 0;
        // OJO: LWJGL devuelve el uint32 como int con signo (4 GB = -1): hay que leerlo sin signo. (x_x)
        long maxRango = storage
                ? Integer.toUnsignedLong(DeviceManager.deviceProperties.limits().maxStorageBufferRange())
                : Long.MAX_VALUE;
        long deseado = virtualDeseado(initialBytes, virtualMinBytes, maxRango);
        long inicialRedondeado = ((long) initialBytes + PAGE_BYTES - 1) / PAGE_BYTES * PAGE_BYTES;
        if (deseado < inicialRedondeado) {
            Initializer.LOGGER.info("[arena] sparse NO aplica: inicial={} B > tope virtual={} B (storage={})",
                    initialBytes, deseado, storage);
            return null;
        }
        VkDevice device = DeviceManager.vkDevice;
        try (MemoryStack stack = stackPush()) {
            VkBufferCreateInfo info = VkBufferCreateInfo.calloc(stack);
            info.sType(VK_STRUCTURE_TYPE_BUFFER_CREATE_INFO);
            info.flags(VK_BUFFER_CREATE_SPARSE_BINDING_BIT | VK_BUFFER_CREATE_SPARSE_RESIDENCY_BIT);
            info.size(deseado);
            info.usage(VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | usageFlags);
            info.sharingMode(VK_SHARING_MODE_EXCLUSIVE);
            LongBuffer pBuffer = stack.mallocLong(1);
            int res = vkCreateBuffer(device, info, null, pBuffer);
            if (res != VK_SUCCESS) {
                Initializer.LOGGER.info("[arena] sparse NO aplica: vkCreateBuffer={}", res);
                return null;
            }
            long id = pBuffer.get(0);
            VkMemoryRequirements req = VkMemoryRequirements.calloc(stack);
            vkGetBufferMemoryRequirements(device, id, req);
            long alignment = Math.max(1L, req.alignment());
            int page = PAGE_BYTES;
            if (page % alignment != 0) {
                page = (int) (((long) page + alignment - 1) / alignment * alignment);
            }
            int tipo = -1;
            VkMemoryType.Buffer tipos = DeviceManager.memoryProperties.memoryTypes();
            for (int i = 0; i < tipos.capacity(); i++) {
                if ((req.memoryTypeBits() & (1 << i)) != 0
                        && (tipos.get(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
                    tipo = i;
                    break;
                }
            }
            if (tipo < 0) {
                vkDestroyBuffer(device, id, null);
                Initializer.LOGGER.info("[arena] sparse NO aplica: sin tipo de memoria LOCAL para el buffer");
                return null;
            }
            int capacidadPaginas = (int) (deseado / page);
            SparseBuffer b = new SparseBuffer(device, id, page, tipo, capacidadPaginas,
                    (int) deseado, VK_BUFFER_USAGE_TRANSFER_DST_BIT
                            | VK_BUFFER_USAGE_TRANSFER_SRC_BIT | usageFlags);
            try {
                b.asegurarBytes(initialBytes, false);
            } catch (RuntimeException ex) {
                vkDestroyBuffer(device, id, null);
                throw ex;
            }
            Initializer.LOGGER.info("[arena] sparse {} inicial={} MB virtual={} MB pagina={} B bloques={}",
                    (usageFlags & VK_BUFFER_USAGE_VERTEX_BUFFER_BIT) != 0 ? "VERTEX" : "INDEX",
                    initialBytes / 1048576, (int) deseado / 1048576, page, b.bloques.size());
            return b;
        }
    }

    /** Ata las paginas necesarias para cubrir `bytes` (si ya estaban, no hace nada). (o_-) */
    public void asegurarBytes(int bytes, boolean cuentaCrece) {
        int paginas = (bytes + pageBytes - 1) / pageBytes;
        if (paginas <= this.paginasAtadas) {
            return;
        }
        if (paginas > this.capacidadPaginas) {
            throw new IllegalStateException("arena sparse sin capacidad virtual: pide " + bytes
                    + " B y la capacidad es " + ((long) capacidadPaginas * pageBytes) + " B");
        }
        int nuevas = paginas - this.paginasAtadas;
        while ((long) bloques.size() * PAGINAS_POR_BLOQUE < paginas) {
            bloques.add(crearBloque());
        }
        bindPaginas(this.paginasAtadas, paginas);
        this.paginasAtadas = paginas;
        if (cuentaCrece) {
            CRECIMIENTOS.incrementAndGet();
            PAGINAS_ATADAS.addAndGet(nuevas);
        }
        PAGINAS_TOTAL.addAndGet(nuevas);
        this.usedBytes = Math.max(this.usedBytes, bytes);
    }

    private long crearBloque() {
        try (MemoryStack stack = stackPush()) {
            VkMemoryAllocateInfo ai = VkMemoryAllocateInfo.calloc(stack);
            ai.sType(VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO);
            ai.allocationSize((long) PAGINAS_POR_BLOQUE * pageBytes);
            ai.memoryTypeIndex(tipoMemoria);
            LongBuffer pMem = stack.mallocLong(1);
            int res = vkAllocateMemory(device, ai, null, pMem);
            if (res != VK_SUCCESS) {
                throw new IllegalStateException("arena sparse: vkAllocateMemory de bloque fallo (" + res + ")");
            }
            return pMem.get(0);
        }
    }

    private void bindPaginas(int desde, int hasta) {
        int n = hasta - desde;
        VkSparseMemoryBind.Buffer binds = VkSparseMemoryBind.calloc(n);
        try {
            for (int i = 0; i < n; i++) {
                int pagina = desde + i;
                long bloque = bloques.get(pagina / PAGINAS_POR_BLOQUE);
                VkSparseMemoryBind b = binds.get(i);
                b.resourceOffset((long) pagina * pageBytes);
                b.size(pageBytes);
                b.memory(bloque);
                b.memoryOffset((long) (pagina % PAGINAS_POR_BLOQUE) * pageBytes);
                b.flags(0);
            }
            try (MemoryStack stack = stackPush()) {
                VkSparseBufferMemoryBindInfo.Buffer infos =
                        VkSparseBufferMemoryBindInfo.calloc(1, stack);
                infos.get(0).buffer(this.id).pBinds(binds);
                VkBindSparseInfo info = VkBindSparseInfo.calloc(stack);
                info.sType(VK_STRUCTURE_TYPE_BIND_SPARSE_INFO);
                info.pBufferBinds(infos);
                VkFenceCreateInfo fi = VkFenceCreateInfo.calloc(stack);
                fi.sType(VK_STRUCTURE_TYPE_FENCE_CREATE_INFO);
                LongBuffer pFence = stack.mallocLong(1);
                if (vkCreateFence(device, fi, null, pFence) != VK_SUCCESS) {
                    throw new IllegalStateException("arena sparse: vkCreateFence fallo");
                }
                long fence = pFence.get(0);
                try {
                    Queue graficos = DeviceManager.getGraphicsQueue();
                    synchronized (graficos) {
                        VkQueue cola = graficos.queue();
                        int res = vkQueueBindSparse(cola, info, fence);
                        if (res != VK_SUCCESS) {
                            throw new IllegalStateException("arena sparse: vkQueueBindSparse=" + res);
                        }
                        int espera = vkWaitForFences(device, fence, true, Long.MAX_VALUE);
                        if (espera != VK_SUCCESS) {
                            throw new IllegalStateException("arena sparse: vkWaitForFences=" + espera);
                        }
                    }
                } finally {
                    vkDestroyFence(device, fence, null);
                }
            }
        } finally {
            binds.free();
        }
    }

    @Override
    public void freeBuffer() {
        if (liberado) {
            return;
        }
        liberado = true;
        long idFinal = this.id;
        List<Long> bloquesFinal = new ArrayList<>(bloques);
        bloques.clear();
        MemoryManager.getInstance().addFrameOp(() -> {
            vkDestroyBuffer(device, idFinal, null);
            for (long b : bloquesFinal) {
                vkFreeMemory(device, b, null);
            }
        });
    }

    /** Capacidad virtual en bytes. (o_-) */
    public int capacidadBytes() {
        return bufferSize;
    }
}
