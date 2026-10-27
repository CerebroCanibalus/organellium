// [DELTA] Organellium (2026-10-27) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opencl.CL10;
import org.lwjgl.opencl.CL11;
import org.lwjgl.opencl.CLEventCallback;
import org.lwjgl.system.MemoryUtil;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-10-27) M3.5a LA PRIMITIVA ASINCRONA del stack GPU (design:
 * `docs/plans/dispatch-c2me-gpuland.md` §5).
 *
 * <p>El pecado que cura: el worker de worldgen ESPERABA al device en su propio hilo (45
 * `clFinish` + readbacks `blocking=true`). Aqui la sincronizacion es EXPLICITA en la cola (el
 * evento del enqueue) y la notificacion al CPU es un CALLBACK que completa un
 * `CompletableFuture`: el hilo que encola NO espera nada. Equivalente OpenCL exacto de
 * `vkQueueSubmit + fence`, con la espera NUNCA en el productor.
 *
 * <h2>Contrato</h2>
 * <ul>
 *   <li>Se encola `clEnqueueReadBuffer(NO bloqueante)` en una cola in-order (las nuestras lo
 *       son) y se ata `clSetEventCallback(CL_COMPLETE)`. Como la cola es in-order, el READ solo
 *       se completa cuando el kernel que escribio `buf` TERMINO: leer el destino dentro del
 *       callback es seguro por contrato de OpenCL.</li>
 *   <li>EL RESULTADO ES JAVA-HIP: el callback convierte el destino off-heap a `int[]` y LIBERA
 *       la memoria off-heap ANTES de completar. Un `ByteBuffer` directo dentro del future seria
 *       un use-after-free programado (el consumidor leeria despues de que el callback solto).</li>
 *   <li>RETENCION ANTI-GC (landmine del plan): el `CLEventCallback` vive en {@code PENDIENTES}
 *       hasta el disparo. Si solo lo referenciara el C side, el GC lo mata y el disparo es
 *       use-after-free en `nvopencl64` (misma familia del errcode_ret heap de M2).</li>
 *   <li>El callback corre en HILO DEL DRIVER: convierte y completa - ⊘ tocar mundo Minecraft.
 *       Quien necesite continuar en otro hilo usa `thenApplyAsync(..., executor)`.</li>
 *   <li>El callback PUEDE NO LLEGAR (driver colgado): quien espera pone SU plazo y cede;
 *       `pendientes()` deja visible la fuga (contadores ⊘ silencios).</li>
 *   <li>`liberarA/liberarB`: handles CL del request que deben vivir hasta la copia (el bufIn
 *       del kernel, etc.) y se sueltan DENTRO del callback. ⊘ soltarlos en el hilo encolador:
 *       el kernel aun no corro.</li>
 * </ul>
 */
public final class OrganelliumGpuAsyncLane {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-GPU");

    /** evento -> pending (retiene callback + destino + buffers del request hasta el disparo). */
    private static final ConcurrentHashMap<Long, Pending> PENDIENTES = new ConcurrentHashMap<>();
    private static final AtomicLong ENCOLADOS = new AtomicLong();
    private static final AtomicLong COMPLETADOS = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();

    private static final class Pending {
        final CLEventCallback callback;
        final ByteBuffer destino;
        final CompletableFuture<int[]> future;
        final int elementos;
        final boolean signo;   // false: & 0xFFFF (indices de hoja); true: short firmado
        final long liberarA, liberarB;

        Pending(CLEventCallback callback, ByteBuffer destino, CompletableFuture<int[]> future,
                int elementos, boolean signo, long liberarA, long liberarB) {
            this.callback = callback;
            this.destino = destino;
            this.future = future;
            this.elementos = elementos;
            this.signo = signo;
            this.liberarA = liberarA;
            this.liberarB = liberarB;
        }
    }

    private OrganelliumGpuAsyncLane() {
    }

    public static String resumen() {
        return "[AsyncLane] encolados=" + ENCOLADOS.get() + " completados=" + COMPLETADOS.get()
                + " fallos=" + FALLOS.get() + " pendientes=" + PENDIENTES.size();
    }

    /** Requests con callback aun no disparado (fuga = algo colgado del lado del driver). */
    public static int pendientes() {
        return PENDIENTES.size();
    }

    /**
     * Readback NO bloqueante de `n` SHORTS desde `buf` (cola in-order). El future se completa
     * con el `int[]` YA en heap Java (unsigned: `& 0xFFFF`). Nunca bloquea al llamador.
     */
    public static CompletableFuture<int[]> readbackShortsAsync(long cola, long buf, int n) {
        return readbackShortsAsync(cola, buf, n, false, 0L, 0L);
    }

    /**
     * Version completa: `signo=true` preserva el signo; `liberarA/B` se sueltan dentro del
     * callback (0 = no). Cualquier camino de fallo completa el future EXCEPCIONALMENTE y suelta
     * TODO lo adquirido (⊘ quedar colgado ni leaking).
     */
    public static CompletableFuture<int[]> readbackShortsAsync(long cola, long buf, int n,
                                                                boolean signo, long liberarA,
                                                                long liberarB) {
        CompletableFuture<int[]> futuro = new CompletableFuture<>();
        if (cola == 0 || buf == 0 || n <= 0) {
            FALLOS.incrementAndGet();
            // Nada adquirido aun: SOLO soltar los handles del request si el llamador los paso
            // (su copia ya no se lanzara jamas).
            liberarMemObjects(liberarA, liberarB);
            futuro.completeExceptionally(new IllegalArgumentException("lane args invalidos"));
            return futuro;
        }
        int bytes = n * 2;
        ByteBuffer destino = MemoryUtil.memAlloc(bytes);
        PointerBuffer evOut = MemoryUtil.memCallocPointer(1);
        int enq;
        try {
            enq = CL10.clEnqueueReadBuffer(cola, buf, false, 0L, destino, (PointerBuffer) null,
                    evOut);
        } catch (Throwable t) {
            liberarPareja(destino, evOut, 0L, liberarA, liberarB);
            FALLOS.incrementAndGet();
            futuro.completeExceptionally(t);
            return futuro;
        }
        long event = evOut.get(0);
        if (enq != CL10.CL_SUCCESS || event == 0L) {
            LOGGER.warn("[W-GPU lane] readback enqueue fallo (err={})", enq);
            liberarPareja(destino, evOut, event, liberarA, liberarB);
            FALLOS.incrementAndGet();
            futuro.completeExceptionally(new IllegalStateException("read enq err=" + enq));
            return futuro;
        }
        MemoryUtil.memFree(evOut);

        // El callback vive en PENDIENTES (clave=event) hasta el disparo: ⊘ GC (landmine).
        org.lwjgl.opencl.CLEventCallbackI cb = (evento, estado, user) -> {
            Pending p = PENDIENTES.remove(evento);
            if (p == null) {
                return;   // huerfano (ya lo cobro otro camino): nada que hacer
            }
            try {
                if (estado == CL10.CL_COMPLETE) {
                    int[] out = new int[p.elementos];
                    java.nio.ShortBuffer sb = p.destino.asShortBuffer();
                    if (p.signo) {
                        for (int i = 0; i < out.length; i++) {
                            out[i] = sb.get(i);
                        }
                    } else {
                        for (int i = 0; i < out.length; i++) {
                            out[i] = sb.get(i) & 0xFFFF;
                        }
                    }
                    COMPLETADOS.incrementAndGet();
                    p.future.complete(out);
                } else {
                    FALLOS.incrementAndGet();
                    p.future.completeExceptionally(
                            new IllegalStateException("evento cl termino con estado " + estado));
                }
            } catch (Throwable t) {
                FALLOS.incrementAndGet();
                p.future.completeExceptionally(t);
            } finally {
                liberarPareja(p.destino, null, evento, p.liberarA, p.liberarB);
                p.callback.free();
            }
        };
        CLEventCallback cont = CLEventCallback.create(cb);
        PENDIENTES.put(event, new Pending(cont, destino, futuro, n, signo, liberarA, liberarB));
        int setErr = CL11.clSetEventCallback(event, CL10.CL_COMPLETE, cont, 0L);
        if (setErr != CL10.CL_SUCCESS) {
            // El callback jamas corriera: soltar TODO aqui (incluidos los handles del request).
            PENDIENTES.remove(event);
            cont.free();
            MemoryUtil.memFree(destino);
            CL10.clReleaseEvent(event);
            liberarMemObjects(liberarA, liberarB);
            FALLOS.incrementAndGet();
            futuro.completeExceptionally(new IllegalStateException("setEventCallback err=" + setErr));
            return futuro;
        }
        ENCOLADOS.incrementAndGet();
        return futuro;
    }

    /** Suelta destino off-heap + (si existe) PointerBuffer de evento + evento + mem-objects. */
    private static void liberarPareja(ByteBuffer destino, PointerBuffer ev, long event,
                                      long liberarA, long liberarB) {
        if (destino != null) {
            MemoryUtil.memFree(destino);
        }
        if (ev != null) {
            MemoryUtil.memFree(ev);
        }
        if (event != 0L) {
            CL10.clReleaseEvent(event);
        }
        liberarMemObjects(liberarA, liberarB);
    }

    private static void liberarMemObjects(long a, long b) {
        if (a != 0L) {
            CL10.clReleaseMemObject(a);
        }
        if (b != 0L) {
            CL10.clReleaseMemObject(b);
        }
    }
}
