// [DELTA] (2026-10-28) - Module: neoforge
package team.visceral.organellium.render.bridge.cauce.vk;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import net.vulkanmod.vulkan.memory.StagingBuffer;
import org.lwjgl.system.MemoryUtil;

import java.nio.ByteBuffer;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.LockSupport;

/**
 * C2 de Cauce-V: el memcpy de subida sale del hilo de render.
 *
 * <p><b>Que hace</b>: cada subida de geometria (vertex/index de una seccion) se entrega a uno de
 * los workers del carril UPLOAD, que la copia a <b>su</b> arena de staging (una por worker y por
 * ranura de frame, mapeada y persistente). El hilo de render solo graba los
 * {@code vkCmdCopyBuffer} al final del frame, en un unico command buffer de transferencia: eso son
 * unas decenas de llamadas de ~100 ns, no los memcpy de decenas de KB a MB.</p>
 *
 * <p><b>Que NO hace</b> (desviacion consciente del documento, con motivo): el documento pide
 * command buffers secundarios grabados por cada carril. Aqui el registro sigue en el hilo de
 * render porque (a) crear objetos Vulkan desde hilos de la casa sin poder validar en runtime es
 * riesgo gratis, y (b) el coste medible es el memcpy, no el {@code vkCmdCopyBuffer}. La union es
 * una sola por frame ({@link #drain(long)}), no una espera de GPU.</p>
 *
 * <p><b>Ciclo de vida de la arena</b>: la arena de (worker, frame) no se puede reciclar hasta que
 * la GPU haya terminado de leerla. Se resetea en {@code Renderer.preInitFrame} DESPUES de la
 * espera por frame de C0 ({@link CauceFrameSync#waitFrame}), que es la que garantiza que las
 * copias de ese frame estan hechas.</p>
 *
 * <p>Si la arena del frame no tiene sitio para una subida, ese trabajo se marca {@code global} y
 * lo copia el hilo de render por el staging de siempre: degradacion, no corrupcion.</p>
 */
public final class VkUploadCarousel {

    /** Graba una copia ya staged. Lo implementa {@code UploadManager}. */
    public interface CopySink {
        void record(long stagingBufferId, long stagingOffset, long dstBufferId, long dstOffset, int size);
    }

    private static final int DEFAULT_ARENA_BYTES = 4 * 1024 * 1024;

    private final int frames;
    private final int arenaBytes;
    private final Worker[] workers;
    private final int workerCount;

    private final AtomicInteger outstanding = new AtomicInteger();
    private int roundRobin;

    private final AtomicLong submitted = new AtomicLong();
    private final AtomicLong arenaCopies = new AtomicLong();
    private final AtomicLong globalCopies = new AtomicLong();
    private final AtomicLong bytes = new AtomicLong();
    private final AtomicLong waitNanos = new AtomicLong();
    private final AtomicLong forcedWaits = new AtomicLong();

    public VkUploadCarousel(int workerCount, int frames, int arenaBytes) {
        this.workerCount = Math.max(1, workerCount);
        this.frames = Math.max(1, frames);
        this.arenaBytes = arenaBytes > 0 ? arenaBytes : DEFAULT_ARENA_BYTES;
        this.workers = new Worker[this.workerCount];

        for (int i = 0; i < this.workerCount; i++) {
            this.workers[i] = new Worker(i);
        }

        // [DELTA] (2026-10-28) Las arenas se crean AQUI, en el hilo de render, y no en el worker:
        // crear buffers Vulkan desde hilos de la casa es riesgo gratis y no hace falta. (o_o)
        for (int i = 0; i < this.workerCount; i++) {
            this.workers[i].allocateArenas();
            this.workers[i].start();
        }

        Initializer.LOGGER.info("[upload] carril de subida ON: workers={} arena_mb={} frames={} total_mb={}",
                this.workerCount, this.arenaBytes / (1024 * 1024), this.frames,
                (this.workerCount * this.frames * this.arenaBytes) / (1024 * 1024));

        CauceVkStats.register(this::statsAndReset);
    }

    /**
     * C2 exige C0: la arena de un frame solo se puede reciclar cuando las copias de ese frame han
     * terminado, y esa garantia la da {@link CauceFrameSync}. Encender UPLOAD sin SYNC no se
     * permite (se queda apagado y se avisa una vez). (o_o)
     */
    public static boolean enabled() {
        return CauceVkConfig.UPLOAD && CauceVkConfig.SYNC;
    }

    /**
     * Entrega una subida al carril. Toma posesion de {@code src} cuando {@code releaseSrc} es true:
     * el ByteBuffer se libera despues del memcpy, nunca antes.
     */
    public void submit(long dstBufferId, long dstOffset, int size, ByteBuffer src, boolean releaseSrc) {
        if (size <= 0) {
            if (releaseSrc) {
                MemoryUtil.memFree(src);
            }

            return;
        }

        Worker worker = this.workers[this.roundRobin++ % this.workerCount];
        Job job = new Job(dstBufferId, dstOffset, size, src, releaseSrc, Renderer.getCurrentFrame());

        this.outstanding.incrementAndGet();
        this.submitted.incrementAndGet();
        this.bytes.addAndGet(size);

        worker.jobs.add(job);
        worker.wake();
    }

    /** Hilo de render: espera a que el carril termine lo encolado. Una union por frame. */
    public void drain(long budgetNanos) {
        long start = System.nanoTime();

        while (this.outstanding.get() != 0) {
            LockSupport.parkNanos(20_000L);

            if (System.nanoTime() - start > budgetNanos) {
                // No se puede abandonar: el worker tiene el src en la mano. Se apunta y se sigue. (x_x)
                this.forcedWaits.incrementAndGet();
                budgetNanos = Long.MAX_VALUE / 4;
            }
        }

        this.waitNanos.addAndGet(System.nanoTime() - start);
    }

    /** Hilo de render, tras {@link #drain}: graba las copias ya staged. */
    public void record(CopySink sink) {
        for (int i = 0; i < this.workerCount; i++) {
            Worker worker = this.workers[i];
            Job job;

            while ((job = worker.done.poll()) != null) {
                if (job.needsGlobal) {
                    this.globalCopies.incrementAndGet();

                    StagingBuffer staging = Vulkan.getStagingBuffer();
                    staging.copyBuffer(job.size, job.src);
                    sink.record(staging.getId(), staging.getOffset(), job.dstBufferId, job.dstOffset, job.size);
                } else {
                    this.arenaCopies.incrementAndGet();
                    sink.record(job.stagingBufferId, job.stagingOffset, job.dstBufferId, job.dstOffset, job.size);
                }

                if (job.releaseSrc) {
                    MemoryUtil.memFree(job.src);
                }
            }
        }
    }

    /** Recicla las arenas del frame que C0 acaba de confirmar como libres. */
    public void resetFrame(int frame) {
        for (int i = 0; i < this.workerCount; i++) {
            this.workers[i].resetFrame(frame);
        }
    }

    public void shutdown() {
        for (int i = 0; i < this.workerCount; i++) {
            this.workers[i].stop();
        }

        for (int i = 0; i < this.workerCount; i++) {
            this.workers[i].join();
            this.workers[i].freeArenas();
        }
    }

    private String statsAndReset() {
        long waits = this.submitted.get();

        String line = String.format(
                "[upload] subidas=%d arena=%d global=%d bytes=%d espera_media_ms=%.3f forzadas=%d",
                waits, this.arenaCopies.getAndSet(0L), this.globalCopies.getAndSet(0L),
                this.bytes.getAndSet(0L),
                waits == 0 ? 0.0d : (this.waitNanos.getAndSet(0L) * 1.0e-6d) / waits,
                this.forcedWaits.getAndSet(0L));

        this.submitted.set(0L);

        return line;
    }

    private static final class Job {
        final long dstBufferId;
        final long dstOffset;
        final int size;
        final ByteBuffer src;
        final boolean releaseSrc;
        final int frame;

        long stagingBufferId;
        long stagingOffset;
        boolean needsGlobal;

        Job(long dstBufferId, long dstOffset, int size, ByteBuffer src, boolean releaseSrc, int frame) {
            this.dstBufferId = dstBufferId;
            this.dstOffset = dstOffset;
            this.size = size;
            this.src = src;
            this.releaseSrc = releaseSrc;
            this.frame = frame;
        }
    }

    private final class Worker implements Runnable {
        private final int index;
        private final ConcurrentLinkedQueue<Job> jobs = new ConcurrentLinkedQueue<>();
        private final ConcurrentLinkedQueue<Job> done = new ConcurrentLinkedQueue<>();
        private final StagingBuffer[] arenas = new StagingBuffer[frames];

        private Thread thread;
        private volatile boolean running = true;

        Worker(int index) {
            this.index = index;
        }

        void start() {
            this.thread = new Thread(this, "cauce-upload-" + this.index);
            this.thread.setDaemon(true);
            this.thread.setPriority(Thread.NORM_PRIORITY);
            this.thread.start();
        }

        void wake() {
            if (this.thread != null) {
                LockSupport.unpark(this.thread);
            }
        }

        @Override
        public void run() {
            while (this.running) {
                Job job = this.jobs.poll();

                if (job == null) {
                    LockSupport.parkNanos(1_000_000L);
                    continue;
                }

                try {
                    runJob(job);
                } catch (Throwable t) {
                    Initializer.LOGGER.error("[upload] fallo copiando {} bytes al buffer {}", job.size, job.dstBufferId, t);

                    if (job.releaseSrc) {
                        MemoryUtil.memFree(job.src);
                    }

                    outstanding.decrementAndGet();
                }
            }
        }

        private void runJob(Job job) {
            StagingBuffer arena = arena(job.frame);

            if (arena == null || job.size > arenaBytes - arena.getUsedBytes()) {
                job.needsGlobal = true;
            } else {
                arena.copyBuffer(job.size, job.src);
                job.stagingBufferId = arena.getId();
                job.stagingOffset = arena.getOffset();
            }

            this.done.add(job);
            outstanding.decrementAndGet();
        }

        void allocateArenas() {
            for (int i = 0; i < this.arenas.length; i++) {
                this.arenas[i] = new StagingBuffer(arenaBytes);
            }
        }

        private StagingBuffer arena(int frame) {
            int slot = Math.floorMod(frame, frames);
            return this.arenas[slot];
        }

        void resetFrame(int frame) {
            int slot = Math.floorMod(frame, frames);
            StagingBuffer arena = this.arenas[slot];

            if (arena != null) {
                arena.reset();
            }
        }

        void stop() {
            this.running = false;
            this.wake();
        }

        void join() {
            if (this.thread == null) {
                return;
            }

            try {
                this.thread.join(1000L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        void freeArenas() {
            for (int i = 0; i < this.arenas.length; i++) {
                if (this.arenas[i] != null) {
                    this.arenas[i].freeBuffer();
                    this.arenas[i] = null;
                }
            }

            Job job;

            while ((job = this.jobs.poll()) != null) {
                if (job.releaseSrc) {
                    MemoryUtil.memFree(job.src);
                }

                outstanding.decrementAndGet();
            }

            while ((job = this.done.poll()) != null) {
                if (job.releaseSrc) {
                    MemoryUtil.memFree(job.src);
                }
            }
        }
    }
}