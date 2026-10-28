// [DELTA] (2026-10-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.vk;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Synchronization;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.queue.CommandPool;
import net.vulkanmod.vulkan.util.VUtil;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDevice;
import org.lwjgl.vulkan.VkSemaphoreCreateInfo;

import java.nio.LongBuffer;

import static org.lwjgl.vulkan.VK10.*;

/**
 * C0 de Cauce-V: marco de sincronizacion por frame.
 *
 * <p>Que cambia respecto del camino de hoy ({@link Synchronization}):</p>
 * <ul>
 *   <li>Los fences de las copias de transferencia se apuntan <b>por frame</b>. Se espera solo el
 *       frame que se esta reciclando, con presupuesto acotado; nunca el pool global de 50 con
 *       {@code UINT64_MAX} antes de cada {@code vkQueueSubmit}.</li>
 *   <li>La dependencia transfer -&gt; graphics deja de ser una espera de CPU y pasa a ser <b>un
 *       semaforo binario por submit</b>: el submit de graphics del frame espera los semaforos que
 *       el transfer senalo en ese mismo frame. Eso es lo que permite quitar el
 *       {@code waitFences()} previo a cada submit sin perder la visibilidad de la geometria
 *       recien subida (el par signal/wait ES la dependencia de memoria, y no cuesta CPU).</li>
 *   <li>La CPU puede ir por delante: el frame N ya no espera copias del frame N.</li>
 * </ul>
 *
 * <p><b>Ciclo de vida del semaforo</b> (esto es la trampa, no el fence): un semaforo binario no se
 * puede volver a senalar mientras tenga una espera pendiente (VUID vkQueueSubmit). Por eso el pool
 * es de propiedad, no por indice de frame: un semaforo pasa SIGNALED -&gt; CONSUMED con el fence del
 * submit de graphics que lo espero, y solo vuelve a FREE cuando <b>ese</b> fence senala. Se recicla
 * por estado real, no por suposicion.</p>
 *
 * <p>[DELTA] (2026-10-28) <b>EL ENLACE</b> ({@link Enlace}): las seis llamadas a Vulkan de esta
 * clase pasan por una interfaz. Con el enlace real el comportamiento es exactamente el de antes
 * (y es lo unico que se usa en el juego); con un enlace falso la MAQUINA DE ESTADOS -- el pool de
 * semaforos con propiedad, los fences por frame y los huerfanos -- se puede ejercitar en un JUnit
 * sin GPU. Motivo: C0 tenia CERO verificacion de runtime y la spec no se puede leer como si fuera
 * evidencia (`CauceFrameSyncTest`). (o_O)</p>
 *
 * <p>Solo se usa cuando {@link CauceVkConfig#SYNC} esta encendido; con la bandera apagada todos los
 * puntos de entrada delegan en {@link Synchronization} (camino identico al de hoy).</p>
 */
public final class CauceFrameSync {

    private static final int FREE = 0;
    private static final int SIGNALLED = 1;
    private static final int CONSUMED = 2;

    private static final int MAX_SEMAPHORES = 256;

    /**
     * Techo de semaforos por frame. Cada submit de transferencia pide uno; una carga inicial
     * puede pedir cientos (texturas, indirectos, geometria) y un {@code waitSemaphoreCount} de
     * miles es caro. Al pasar el techo se cae al camino legacy (fence en el pool) SOLO para ese
     * frame, y el submit de graphics espera tambien el pool: correcto, y la linea {@code [sync]}
     * lo cuenta como {@code legacy=1}.
     */
    private static final int MAX_SEMAPHORES_PER_FRAME = 32;

    private static volatile CauceFrameSync INSTANCE;

    /**
     * [DELTA] (2026-10-28) LAS SEIS LLAMADAS A VULKAN, detras de una interfaz. No es abstraccion
     * por gusto: es lo unico que separa "compila" de "la maquina de estados esta probada".
     * (x_x)
     */
    public interface Enlace {
        /** Crea un semaforo binario y devuelve su handle. (o_-) */
        long crearSemaforo();

        /** Destruye un semaforo (en cierre, con el device ya idle). (o_-) */
        void destruirSemaforo(long handle);

        /** true si el fence YA senalo. (o_-) */
        boolean fenceSenalado(long fence);

        /**
         * Espera los primeros {@code n} fences. Devuelve true si TODOS senalaron antes de
         * {@code timeoutNanos} ({@code UINT64_MAX} = sin limite). (o_-)
         */
        boolean esperarFences(long[] fences, int n, long timeoutNanos);

        /** El fence con el que se puede saber que un command buffer termino. (o_-) */
        long fenceDe(CommandPool.CommandBuffer commandBuffer);

        /** Devuelve el command buffer a la cola de disponibles. (o_-) */
        void reiniciar(CommandPool.CommandBuffer commandBuffer);
    }

    /** El enlace de produccion: exactamente las llamadas que habia antes de existir la interfaz. */
    private static final Enlace VULKAN = new Enlace() {
        @Override
        public long crearSemaforo() {
            try (MemoryStack stack = MemoryStack.stackPush()) {
                VkSemaphoreCreateInfo info = VkSemaphoreCreateInfo.calloc(stack);
                info.sType(VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO);

                LongBuffer handle = stack.mallocLong(1);

                if (vkCreateSemaphore(Vulkan.getVkDevice(), info, null, handle) != VK_SUCCESS) {
                    throw new IllegalStateException(
                            "[cauce] no se pudo crear el semaforo de transferencia");
                }

                return handle.get(0);
            }
        }

        @Override
        public void destruirSemaforo(long handle) {
            VkDevice device = Vulkan.getVkDevice();

            if (device == null) {
                return;
            }

            vkDestroySemaphore(device, handle, null);
        }

        @Override
        public boolean fenceSenalado(long fence) {
            if (fence == 0L) {
                return true;
            }

            return vkGetFenceStatus(Vulkan.getVkDevice(), fence) == VK_SUCCESS;
        }

        @Override
        public boolean esperarFences(long[] fences, int n, long timeoutNanos) {
            VkDevice device = Vulkan.getVkDevice();

            try (MemoryStack stack = MemoryStack.stackPush()) {
                LongBuffer buffer = stack.mallocLong(n);

                for (int i = 0; i < n; i++) {
                    buffer.put(i, fences[i]);
                }

                return vkWaitForFences(device, buffer, true, timeoutNanos) == VK_SUCCESS;
            }
        }

        @Override
        public long fenceDe(CommandPool.CommandBuffer commandBuffer) {
            return commandBuffer.getFence();
        }

        @Override
        public void reiniciar(CommandPool.CommandBuffer commandBuffer) {
            commandBuffer.reset();
        }
    };

    private final int frames;
    private final FrameRing[] rings;
    private final Enlace enlace;

    private long[] semaphoreHandles;
    private long[] semaphoreConsumerFence;
    private int[] semaphoreState;
    private int semaphorePoolSize;

    // Metricas (hilo de render). (o_o)
    private long transferSubmits;
    private long waitCalls;
    private long waitTimeouts;
    private long waitedNanos;
    private long maxWaitNanos;
    private long fencesWaited;
    private long semaphoresSignalled;
    private long forcedReuse;
    private long overflowed;
    private long legacySubmits;
    private long pendingSemaphoresMax;
    private int semaphorePoolMax;

    // [DELTA] (2026-10-28) LA ESPERA DEL FENCE DE GRAFICOS (ver `Renderer.preInitFrame`): se
    // cuenta aparte porque NO es la espera de C0. C0 mide las copias de transferencia; esta mide
    // que la ranura de frame que se va a reescribir ya no la lee la GPU. Sumarlas en
    // `espera_media_ms` esconderia un frame atascado detras de un numero limpio. (x_x)
    private long graphicsWaits;
    private long graphicsWaitNanos;
    private long graphicsMaxNanos;
    private long graphicsOrphans;

    private CauceFrameSync(int frames) {
        this(frames, VULKAN);
    }

    /** [DELTA] (2026-10-28) Constructor con enlace: el que usa el test, sin device. (o_-) */
    CauceFrameSync(int frames, Enlace enlace) {
        this.frames = Math.max(1, frames);
        this.enlace = enlace;
        this.rings = new FrameRing[this.frames];
        this.semaphoreHandles = new long[8];
        this.semaphoreConsumerFence = new long[8];
        this.semaphoreState = new int[8];

        for (int i = 0; i < this.frames; i++) {
            this.rings[i] = new FrameRing(4);
        }
    }

    public static boolean enabled() {
        return CauceVkConfig.SYNC;
    }

    public static CauceFrameSync get() {
        CauceFrameSync instance = INSTANCE;

        if (instance != null) {
            return instance;
        }

        synchronized (CauceFrameSync.class) {
            if (INSTANCE == null) {
                // [DELTA] (2026-10-28) el registro del instrumento se mueve AQUI (antes vivia en
                // el constructor): una instancia de test no puede apuntarse al bucle de metricas
                // del juego ni retener su supplier. (mu_mu)
                CauceFrameSync nuevo = new CauceFrameSync(Math.max(1, Renderer.getFramesNum()));
                CauceVkStats.register(nuevo::statsAndReset);
                INSTANCE = nuevo;
            }

            return INSTANCE;
        }
    }

    // ------------------------------------------------------------------
    // Punto de entrada comun: el call site no decide, decide la bandera. (^_^)
    // ------------------------------------------------------------------

    /**
     * Reserva un semaforo binario para el submit de transferencia que va a ocurrir ahora.
     * Devuelve 0 con la bandera apagada; 0 es lo que {@code Queue.submitCommands} interpreta
     * como "sin semaforo" (camino legacy).
     */
    public static long acquireSemaphore() {
        if (!enabled()) {
            return 0L;
        }

        return get().reserveSemaphore(Renderer.getCurrentFrame());
    }

    /**
     * Registra una submission de transferencia ya enviada: fence por frame y semaforo pendiente.
     * Con la bandera apagada delega en el camino de siempre.
     */
    public static void afterTransferSubmit(CommandPool.CommandBuffer commandBuffer, long semaphore) {
        if (!enabled()) {
            Synchronization.INSTANCE.addCommandBuffer(commandBuffer);
            return;
        }

        get().track(Renderer.getCurrentFrame(), commandBuffer, semaphore);
    }

    /**
     * true si en este frame hubo algun submit que no pudo llevar semaforo (techo alcanzado):
     * el submit de graphics tiene que esperar tambien el pool legacy. Consume el flag.
     */
    public static boolean takeLegacyWait(int frame) {
        if (!enabled()) {
            return true;
        }

        return get().takeLegacyWaitFor(frame);
    }

    /**
     * Se llama cuando el fence del frame acaba de senalar ({@code Renderer.beginFrame}): los
     * semaforos que espero ese submit ya no tienen operaciones pendientes y vuelven a FREE sin
     * tener que preguntar por estado. Es el evento exacto, no una suposicion. (^-^)
     */
    public static void onFrameWaited(long fence) {
        if (!enabled() || fence == 0L) {
            return;
        }

        get().releaseConsumedBy(fence);
    }

    synchronized void releaseConsumedBy(long fence) {
        for (int i = 0; i < this.semaphorePoolSize; i++) {
            if (this.semaphoreState[i] == CONSUMED && this.semaphoreConsumerFence[i] == fence) {
                this.semaphoreState[i] = FREE;
            }
        }
    }

    // ------------------------------------------------------------------
    // Pool de semaforos con propiedad real (o_o)
    // ------------------------------------------------------------------

    synchronized long reserveSemaphore(int frame) {
        FrameRing ring = ring(frame);

        if (ring.pendingSemaphoreCount >= MAX_SEMAPHORES_PER_FRAME) {
            ring.legacyWait = true;
            this.legacySubmits++;
            return 0L;
        }

        int slot = takeFreeSlot();
        this.semaphoreState[slot] = SIGNALLED;

        if (ring.pendingSemaphoreCount >= ring.pendingSemaphoreSlots.length) {
            int[] grown = new int[ring.pendingSemaphoreSlots.length * 2];
            System.arraycopy(ring.pendingSemaphoreSlots, 0, grown, 0, ring.pendingSemaphoreSlots.length);
            ring.pendingSemaphoreSlots = grown;
        }

        ring.pendingSemaphoreSlots[ring.pendingSemaphoreCount++] = slot;

        this.semaphoresSignalled++;

        if (ring.pendingSemaphoreCount > this.pendingSemaphoresMax) {
            this.pendingSemaphoresMax = ring.pendingSemaphoreCount;
        }

        return this.semaphoreHandles[slot];
    }

    private int takeFreeSlot() {
        for (int i = 0; i < this.semaphorePoolSize; i++) {
            if (this.semaphoreState[i] == CONSUMED && this.enlace.fenceSenalado(this.semaphoreConsumerFence[i])) {
                this.semaphoreState[i] = FREE;
            }

            if (this.semaphoreState[i] == FREE) {
                return i;
            }
        }

        if (this.semaphorePoolSize < MAX_SEMAPHORES) {
            return growSlot();
        }

        // Techo del pool: se fuerza la espera del consumidor mas viejo una sola vez. (x_x)
        for (int i = 0; i < this.semaphorePoolSize; i++) {
            if (this.semaphoreState[i] == CONSUMED) {
                long[] uno = {this.semaphoreConsumerFence[i]};
                this.enlace.esperarFences(uno, 1, VUtil.UINT64_MAX);
                this.semaphoreState[i] = FREE;
                this.forcedReuse++;
                return i;
            }
        }

        // Todo SIGNALLED sin consumidor todavia: no se puede senalar dos veces, se crece fuera del techo. (x_x)
        this.overflowed++;
        return growSlot();
    }

    private int growSlot() {
        int slot = this.semaphorePoolSize++;

        if (slot >= this.semaphoreHandles.length) {
            int newSize = this.semaphoreHandles.length * 2;
            this.semaphoreHandles = grow(this.semaphoreHandles, newSize);
            this.semaphoreConsumerFence = grow(this.semaphoreConsumerFence, newSize);
            this.semaphoreState = grow(this.semaphoreState, newSize);
        }

        this.semaphoreHandles[slot] = this.enlace.crearSemaforo();
        this.semaphoreState[slot] = FREE;

        if (this.semaphorePoolSize > this.semaphorePoolMax) {
            this.semaphorePoolMax = this.semaphorePoolSize;
        }

        return slot;
    }

    private static long[] grow(long[] array, int size) {
        long[] grown = new long[size];
        System.arraycopy(array, 0, grown, 0, array.length);
        return grown;
    }

    private static int[] grow(int[] array, int size) {
        int[] grown = new int[size];
        System.arraycopy(array, 0, grown, 0, array.length);
        return grown;
    }

    // ------------------------------------------------------------------
    // Estado por frame
    // ------------------------------------------------------------------

    synchronized void track(int frame, CommandPool.CommandBuffer commandBuffer, long semaphore) {
        FrameRing ring = ring(frame);

        // El fence se apunta SIEMPRE: es la garantia de que la copia termino antes de reciclar
        // el staging de este frame. (^-^)
        ring.fences.add(this.enlace.fenceDe(commandBuffer));
        this.transferSubmits++;

        if (semaphore == 0L) {
            // Submit sin semaforo (techo alcanzado): el pool legacy es el dueno del reset; apuntarlo
            // tambien aqui lo devolveria dos veces a la cola de disponibles. (x_x)
            Synchronization.INSTANCE.addCommandBuffer(commandBuffer);
            ring.legacyWait = true;
            this.legacySubmits++;
            return;
        }

        ring.commandBuffers.add(commandBuffer);
    }

    synchronized boolean takeLegacyWaitFor(int frame) {
        FrameRing ring = ring(frame);
        boolean legacy = ring.legacyWait;
        ring.legacyWait = false;
        return legacy;
    }

    /** Indice seguro: si frameQueueSize cambia en caliente, no se sale del array. (o_o) */
    private FrameRing ring(int frame) {
        return this.rings[Math.floorMod(frame, this.frames)];
    }

    /** Cuantos semaforos de transferencia espera el submit de graphics de este frame. */
    public synchronized int pendingSemaphoreCount(int frame) {
        return ring(frame).pendingSemaphoreCount;
    }

    /** Handle de la i-esima espera pendiente del frame. */
    public synchronized long pendingSemaphore(int frame, int index) {
        int slot = ring(frame).pendingSemaphoreSlots[index];
        return this.semaphoreHandles[slot];
    }

    /**
     * El submit de graphics ya espera esos semaforos: quedan CONSUMED hasta que senale su fence.
     * {@code consumerFence} es el fence del submit de graphics que los espera.
     */
    public synchronized void clearPendingSemaphores(int frame, long consumerFence) {
        FrameRing ring = ring(frame);

        for (int i = 0; i < ring.pendingSemaphoreCount; i++) {
            int slot = ring.pendingSemaphoreSlots[i];
            this.semaphoreState[slot] = CONSUMED;
            this.semaphoreConsumerFence[slot] = consumerFence;
        }

        ring.pendingSemaphoreCount = 0;
    }

    /**
     * Espera acotada de las copias de transferencia del frame antes de reciclar su staging.
     * Si el presupuesto se agota se apunta {@code huerfanos} y se espera sin limite (no se puede
     * reutilizar memoria que la GPU sigue leyendo). Devuelve true si se espero dentro del presupuesto.
     */
    public boolean waitFrame(int frame, long budgetNanos) {
        FrameRing ring;
        int count;

        synchronized (this) {
            ring = ring(frame);
            count = ring.fences.size();
        }

        if (count == 0) {
            return true;
        }

        long start = System.nanoTime();
        boolean idle = waitAll(ring, budgetNanos);
        long elapsed = System.nanoTime() - start;

        synchronized (this) {
            this.waitCalls++;
            this.waitedNanos += elapsed;
            this.fencesWaited += count;

            if (elapsed > this.maxWaitNanos) {
                this.maxWaitNanos = elapsed;
            }

            if (!idle) {
                this.waitTimeouts++;
            }
        }

        if (!idle) {
            waitAll(ring, VUtil.UINT64_MAX);
        }

        synchronized (this) {
            for (int i = 0; i < ring.commandBuffers.size(); i++) {
                this.enlace.reiniciar(ring.commandBuffers.get(i));
            }

            ring.commandBuffers.clear();
            ring.fences.clear();
        }

        return idle;
    }

    /** Espera sin limite (reciclaje de swapchain, cierre). */
    public void waitAllFrames() {
        for (int frame = 0; frame < this.frames; frame++) {
            waitFrame(frame, VUtil.UINT64_MAX);
        }
    }

    private boolean waitAll(FrameRing ring, long timeoutNanos) {
        int count = ring.fences.size();
        long[] fences = new long[count];

        for (int i = 0; i < count; i++) {
            fences[i] = ring.fences.getLong(i);
        }

        return this.enlace.esperarFences(fences, count, timeoutNanos);
    }

    /**
     * [DELTA] (2026-10-28) LA ESPERA QUE CIERRA LA CARRERA HEREDADA. Se llama al principio de
     * {@code Renderer.preInitFrame}, ANTES de subir geometria: el segmento que se va a escribir
     * lo puede estar leyendo el uso anterior de esta misma ranura de frame, cuyo fence de
     * graphics solo se esperaba en {@code beginFrame} (o sea, DESPUES de las subidas).
     *
     * <p>Devuelve los nanosegundos esperados (0 si el fence ya estaba senalado, que es el caso
     * comun: los fences nacen con {@code VK_FENCE_CREATE_SIGNALED_BIT}). (^-^)</p>
     */
    public long waitGraphicsFence(long nanosEsperados, boolean huerfano) {
        synchronized (this) {
            this.graphicsWaits++;
            this.graphicsWaitNanos += nanosEsperados;

            if (nanosEsperados > this.graphicsMaxNanos) {
                this.graphicsMaxNanos = nanosEsperados;
            }

            if (huerfano) {
                this.graphicsOrphans++;
            }
        }

        return nanosEsperados;
    }

    /** Libera los semaforos (Vulkan ya esta idle cuando se llama). */
    public synchronized void destroy() {
        for (int i = 0; i < this.semaphorePoolSize; i++) {
            if (this.semaphoreHandles[i] != 0L) {
                this.enlace.destruirSemaforo(this.semaphoreHandles[i]);
                this.semaphoreHandles[i] = 0L;
            }
        }

        this.semaphorePoolSize = 0;

        for (int i = 0; i < this.frames; i++) {
            this.rings[i].clear();
        }
    }

    // ------------------------------------------------------------------
    // Instrumento (ley L5: linea propia, solo si la capa esta encendida)
    // ------------------------------------------------------------------

    /** Devuelve la linea {@code [sync]} y reinicia los contadores de ventana. */
    public synchronized String statsAndReset() {
        long calls = this.waitCalls;
        long timeouts = this.waitTimeouts;
        double avgMs = calls == 0 ? 0.0d : (this.waitedNanos * 1.0e-6d) / calls;

        String line = String.format(
                "[sync] submits_transfer=%d sems=%d pool=%d/%d sems_max=%d esperas=%d huerfanos=%d "
                        + "espera_media_ms=%.3f espera_max_ms=%.3f fences=%d legacy=%d reuso_forzado=%d desbordes=%d "
                        + "graficos_esperas=%d graficos_media_ms=%.3f graficos_max_ms=%.3f graficos_huerfanos=%d",
                this.transferSubmits, this.semaphoresSignalled, this.semaphorePoolSize, this.semaphorePoolMax,
                this.pendingSemaphoresMax, calls, timeouts, avgMs, this.maxWaitNanos * 1.0e-6d,
                this.fencesWaited, this.legacySubmits, this.forcedReuse, this.overflowed,
                this.graphicsWaits,
                this.graphicsWaits == 0L ? 0.0d : (this.graphicsWaitNanos * 1.0e-6d) / this.graphicsWaits,
                this.graphicsMaxNanos * 1.0e-6d, this.graphicsOrphans);

        this.transferSubmits = 0L;
        this.waitCalls = 0L;
        this.waitTimeouts = 0L;
        this.waitedNanos = 0L;
        this.maxWaitNanos = 0L;
        this.fencesWaited = 0L;
        this.semaphoresSignalled = 0L;
        this.forcedReuse = 0L;
        this.overflowed = 0L;
        this.legacySubmits = 0L;
        this.pendingSemaphoresMax = 0;
        this.graphicsWaits = 0L;
        this.graphicsWaitNanos = 0L;
        this.graphicsMaxNanos = 0L;
        this.graphicsOrphans = 0L;

        return line;
    }

    private static final class FrameRing {
        final LongArrayList fences = new LongArrayList();
        final ObjectArrayList<CommandPool.CommandBuffer> commandBuffers = new ObjectArrayList<>();
        int[] pendingSemaphoreSlots;
        int pendingSemaphoreCount;
        boolean legacyWait;

        FrameRing(int initialSlots) {
            this.pendingSemaphoreSlots = new int[initialSlots];
        }

        void clear() {
            this.fences.clear();
            this.commandBuffers.clear();
            this.pendingSemaphoreCount = 0;
            this.legacyWait = false;
        }
    }
}