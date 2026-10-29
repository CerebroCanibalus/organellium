// [DELTA] (2026-10-28) - Module: neoforge
//
// HILO DE COPIA: un hilo por device que se queda con las DOS esperas de un despacho.
//
// POR QUE EXISTE (medido, G37): un despacho tiene dos esperas y no una. `clFinish` espera a que la
// GPU termine el kernel; `clEnqueueReadBuffer` espera a que el resultado viaje de VRAM a RAM. En G37
// las dos las pagaba el HILO DE FASE: 3012 ms en 729 despachos = **4,13 ms por despacho**, el 18,8 %
// de la pared. La lectura es una espera igual que el finish, asi que L20 la alcanza con el mismo
// derecho.
//
// EL CONTRATO:
//
//   hilo de fase:   pide el trabajo -> DEVUELVE (no espera)
//   hilo de copia:  finish + read bloqueante + entrega el resultado
//   hilo de fase:   al cerrar la VENTANA -> recoge lo ya listo y aplica
//
// CUANDO NO VALE (y por eso hay valvula): si el que llama recoge en el mismo sitio donde encola, el
// hilo de copia solo anade un salto. La regla esta escrita en `docs/plans/revision-diseno.md` §8:
// **hilo de copia solo si entre encolar y recoger hay trabajo de CPU**. Si no lo hay, el problema es
// la ventana (L20, corolario 1), no la copia.
//
// VALVULA: si la cola de copia se atasca (> `organellium.copia.cola`), el trabajo se ejecuta INLINE
// en el que llama. Es el camino de antes: correcto, mas lento. Un hilo de copia colapsado no puede
// parar el worldgen.
//
// INVARIANTE (landmine 25): dentro del hilo de copia se lee BLOQUEANTE. `blocking=false` es ~5x mas
// caro (320 KB: 10 ms vs 0,2 ms). Aqui bloquear es correcto porque NO es la fase. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class HiloCopia {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Copia");

    /** Cuantos trabajos puede tener en vuelo antes de ejecutar inline. (o_-) */
    private static final int MAX_COLA = Math.max(1, Integer.getInteger("organellium.copia.cola", 8));

    /** Techo de espera del que llama. Pasado esto se devuelve null y el llamador cae a CPU. (x_x) */
    private static final long ESPERA_MS = Math.max(500L, Long.getLong("organellium.copia.espera", 8000L));

    private static final AtomicLong COPIAS = new AtomicLong();
    private static final AtomicLong INLINE = new AtomicLong();
    private static final AtomicLong SIN_RESULTADO = new AtomicLong();
    private static final AtomicLong ESPERA_NS = new AtomicLong();
    private static final AtomicLong COPIA_NS = new AtomicLong();

    private static volatile HiloCopia instancia;
    private static volatile boolean avisado;

    private final LinkedBlockingQueue<Runnable> cola = new LinkedBlockingQueue<>();
    private final Thread hilo;

    private HiloCopia() {
        this.hilo = new Thread(this::bucle, "organellium-gpu-copia");
        this.hilo.setDaemon(true);
        // Por debajo del hilo de fase: la copia nunca le roba el nucleo a quien la espera.
        this.hilo.setPriority(Math.max(Thread.MIN_PRIORITY,
                Integer.getInteger("organellium.copia.prioridad", Thread.NORM_PRIORITY - 1)));
        this.hilo.start();
    }

    private void bucle() {
        while (true) {
            try {
                cola.take().run();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Throwable t) {
                // Un trabajo roto no puede matar al hilo: se traga y sigue.
                LOGGER.warn("[copia] trabajo fallo ({}); el hilo sigue", t.toString());
            }
        }
    }

    private static HiloCopia asegurar() {
        HiloCopia h = instancia;
        if (h != null) {
            return h;
        }
        synchronized (HiloCopia.class) {
            if (instancia == null) {
                instancia = new HiloCopia();
                if (!avisado) {
                    avisado = true;
                    LOGGER.info("[copia] hilo de copia creado: la fase deja de pagar finish+read");
                }
            }
            return instancia;
        }
    }

    /**
     * Pide un trabajo de GPU. Devuelve un futuro que se completa en el hilo de copia.
     *
     * <p>Si la cola esta llena, el trabajo corre INLINE en el que llama (camino de antes). (o_-)</p>
     */
    public static <T> CompletableFuture<T> ejecutar(String etiqueta, Supplier<T> trabajo) {
        HiloCopia h = asegurar();
        if (h.cola.size() >= MAX_COLA) {
            long inline = INLINE.incrementAndGet();
            if (inline <= 5 || inline % 100 == 0) {
                LOGGER.warn("[copia] cola llena ({}), {} se ejecuta INLINE en la fase (inline={})",
                        h.cola.size(), etiqueta, inline);
            }
            return CompletableFuture.completedFuture(seguro(trabajo));
        }
        CompletableFuture<T> futuro = new CompletableFuture<>();
        COPIAS.incrementAndGet();
        h.cola.add(() -> {
            long t0 = System.nanoTime();
            try {
                futuro.complete(seguro(trabajo));
            } finally {
                COPIA_NS.addAndGet(System.nanoTime() - t0);
            }
        });
        return futuro;
    }

    /** Recoge el resultado con techo de tiempo. `null` si no llego: el llamador cae a CPU. (x_x) */
    public static <T> T recoger(CompletableFuture<T> futuro, String etiqueta) {
        if (futuro == null) {
            return null;
        }
        long t0 = System.nanoTime();
        try {
            return futuro.get(ESPERA_MS, TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            long n = SIN_RESULTADO.incrementAndGet();
            if (n <= 5 || n % 100 == 0) {
                LOGGER.warn("[copia] {} sin resultado en {} ms (n={}); se cae a CPU",
                        etiqueta, ESPERA_MS, n);
            }
            return null;
        } catch (Throwable t) {
            return null;
        } finally {
            ESPERA_NS.addAndGet(System.nanoTime() - t0);
        }
    }

    private static <T> T seguro(Supplier<T> trabajo) {
        try {
            return trabajo.get();
        } catch (Throwable t) {
            return null;
        }
    }

    /** Canaria: cuantos trabajos pasaron por el hilo, cuantos inline y cuanto se espero. (o_-) */
    public static String resumen() {
        return "copias=" + COPIAS.get() + " inline=" + INLINE.get()
                + " sinResultado=" + SIN_RESULTADO.get()
                + " esperaCopiaMs=" + (ESPERA_NS.get() / 1_000_000L)
                + " trabajoMs=" + (COPIA_NS.get() / 1_000_000L)
                + " cola=" + (instancia == null ? 0 : instancia.cola.size());
    }
}
