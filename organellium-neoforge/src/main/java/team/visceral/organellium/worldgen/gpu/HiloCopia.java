// [DELTA] (2026-10-28) - Module: neoforge
//
// HILOS DE COPIA: se quedan con las DOS esperas de un despacho.
//
// POR QUE EXISTEN (medido, G37): un despacho tiene dos esperas y no una. `clFinish` espera a que la
// GPU termine el kernel; `clEnqueueReadBuffer` espera a que el resultado viaje de VRAM a RAM. En G37
// las dos las pagaba el HILO DE FASE: 3012 ms en 729 despachos = **4,13 ms por despacho**, el 18,8 %
// de la pared.
//
// POR QUE SON VARIOS Y NO UNO (medido, G39): con UN hilo, el que llama esperaba 4674 ms mientras el
// hilo solo trabajaba 3044 ms. La diferencia era COLA: seis workers de worldgen llegan a la vez con
// una ventana de ~8,5 ms cada uno, cada tarea cuesta 5,4 ms en serie, y la sexta termina a los 32 ms
// — muy tarde. Un solo hilo de copia no puede servir a N fases concurrentes.
//
// LO QUE SI Y LO QUE NO: en OpenCL 1.2 NO hay preempcion, asi que un kernel en vuelo ocupa el device
// hasta terminar y no se puede paralelizar ESO. Lo que si se puede es que N despachos ESPEREN en
// paralelo en vez de en fila. Por eso cada hilo tiene SU cola (`dev.colaHilo()`): si compartieran una,
// el `clFinish` de uno esperaria el trabajo de los otros y volveriamos al problema de G34.
//
// EL CONTRATO:
//
//   hilo de fase:   pide el trabajo -> DEVUELVE (no espera)
//   hilo de copia:  finish + read bloqueante + entrega el resultado
//   hilo de fase:   al cerrar la VENTANA -> recoge lo ya listo y aplica
//
// VALVULA: si TODAS las colas estan por encima de `organellium.copia.cola`, el trabajo corre INLINE en
// el que llama. Es el camino de antes: correcto, mas lento. Un pool colapsado no puede parar el
// worldgen.
//
// INVARIANTE (landmine 25): dentro de los hilos de copia se lee BLOQUEANTE. `blocking=false` es ~5x
// mas caro. Aqui bloquear es correcto porque NO es la fase. (o_-)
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

    /**
     * Cuantos hilos de copia. Por defecto 4: menos que los workers de worldgen (6), porque mas
     * despachos en vuelo no compran nada cuando el device es el que reparte, y cada hilo cuesta sus
     * buffers de VRAM. (o_-)
     */
    private static final int HILOS = Math.max(1, Integer.getInteger("organellium.copia.hilos", 4));

    /** Cuantos trabajos puede tener en vuelo CADA hilo antes de que se ejecute inline. (o_-) */
    private static final int MAX_COLA = Math.max(1, Integer.getInteger("organellium.copia.cola", 8));

    /** Techo de espera del que llama. Pasado esto se devuelve null y el llamador cae a CPU. (x_x) */
    private static final long ESPERA_MS = Math.max(500L, Long.getLong("organellium.copia.espera", 8000L));

    private static final AtomicLong COPIAS = new AtomicLong();
    private static final AtomicLong INLINE = new AtomicLong();
    private static final AtomicLong SIN_RESULTADO = new AtomicLong();
    private static final AtomicLong ESPERA_NS = new AtomicLong();
    private static final AtomicLong COPIA_NS = new AtomicLong();
    private static final AtomicLong TURNO = new AtomicLong();

    /** SONDA con nombre propio: latencia de ARRANQUE (pedido -> empieza a ejecutarse). Si esto es
     * grande con las colas vacias, el problema es el planificador y no la cola. (o_-) */
    private static final AtomicLong ARRANQUE_NS = new AtomicLong();

    private static volatile HiloCopia[] trabajadores;

    private final LinkedBlockingQueue<Runnable> cola = new LinkedBlockingQueue<>();
    private final Thread hilo;

    private HiloCopia(int indice) {
        this.hilo = new Thread(this::bucle, "organellium-gpu-copia-" + indice);
        this.hilo.setDaemon(true);
        // POR ENCIMA del hilo de fase, no por debajo. Medido en G41: con prioridad NORM-1 el hilo
        // parkado tardaba **6,9 ms** en arrancar con las colas VACIAS, porque la maquina va
        // sobre-suscrita y un hilo de prioridad baja espera a que los workers suelten nucleo. Y el
        // que espera es la fase: este hilo ES la ruta critica. Cuando esta esperando al device esta
        // parkado, asi que subirlo no le roba CPU a nadie. (x_x)
        this.hilo.setPriority(Math.min(Thread.MAX_PRIORITY,
                Integer.getInteger("organellium.copia.prioridad", Thread.NORM_PRIORITY + 1)));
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

    private static HiloCopia[] asegurar() {
        HiloCopia[] ya = trabajadores;
        if (ya != null) {
            return ya;
        }
        synchronized (HiloCopia.class) {
            if (trabajadores == null) {
                HiloCopia[] creados = new HiloCopia[HILOS];
                for (int i = 0; i < HILOS; i++) {
                    creados[i] = new HiloCopia(i);
                }
                trabajadores = creados;
                LOGGER.info("[copia] {} hilos de copia creados: la fase deja de pagar finish+read",
                        HILOS);
            }
            return trabajadores;
        }
    }

    /**
     * Pide un trabajo de GPU. Devuelve un futuro que se completa en alguno de los hilos de copia.
     *
     * <p>Se elige la cola MAS VACIA (y a igualdad, se rota): repartir por turno estricto deja colas
     * desbalanceadas cuando una tarea es mas cara que otra. (o_-)</p>
     */
    public static <T> CompletableFuture<T> ejecutar(String etiqueta, Supplier<T> trabajo) {
        HiloCopia[] hilos = asegurar();
        HiloCopia elegido = null;
        int menor = Integer.MAX_VALUE;
        int n = hilos.length;
        long turno = TURNO.getAndIncrement();
        for (int i = 0; i < n; i++) {
            HiloCopia h = hilos[(int) ((turno + i) % n)];
            int tam = h.cola.size();
            if (tam < menor) {
                menor = tam;
                elegido = h;
            }
        }
        if (elegido == null || menor >= MAX_COLA) {
            long inline = INLINE.incrementAndGet();
            if (inline <= 5 || inline % 100 == 0) {
                LOGGER.warn("[copia] todas las colas llenas, {} se ejecuta INLINE en la fase (n={})",
                        etiqueta, inline);
            }
            return CompletableFuture.completedFuture(seguro(trabajo));
        }
        CompletableFuture<T> futuro = new CompletableFuture<>();
        COPIAS.incrementAndGet();
        long tEnvio = System.nanoTime();
        elegido.cola.add(() -> {
            ARRANQUE_NS.addAndGet(System.nanoTime() - tEnvio);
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

    /** Canaria: trabajos, inline, espera del que llama, trabajo real y estado de las colas. (o_-) */
    public static String resumen() {
        HiloCopia[] hilos = trabajadores;
        int cola = 0;
        if (hilos != null) {
            for (HiloCopia h : hilos) {
                cola += h.cola.size();
            }
        }
        return "copias=" + COPIAS.get() + " inline=" + INLINE.get()
                + " sinResultado=" + SIN_RESULTADO.get()
                + " arranqueMs=" + (ARRANQUE_NS.get() / 1_000_000L)
                + " esperaCopiaMs=" + (ESPERA_NS.get() / 1_000_000L)
                + " trabajoMs=" + (COPIA_NS.get() / 1_000_000L)
                + " hilos=" + (hilos == null ? 0 : hilos.length)
                + " cola=" + cola;
    }
}
