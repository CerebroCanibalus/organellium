// [DELTA] Organellium (2026-10-22) - EL DESPACHADOR UNICO DE LA GPU.
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

/**
 * EL DESPACHADOR UNICO DE LA GPU: una cola, un consumidor, y PRIORIDAD REAL.
 *
 * <p><b>POR QUE EXISTE</b> (medido el 2026-10-22, cuatro A/B): habia un solo recurso
 * ({@code GPU_LOCK}, un monitor) y tres clases de hilos peleando por el (los 2 del POOL, el
 * Corazon, los workers de worldgen). Resultado: hambruna garantizada y sintomas que se movian de
 * sitio con cada parche:
 *
 * <ul>
 *   <li>sin prioridad: el cuadro (ruta critica) esperaba detras de los 40 kernels de la onda
 *       (8 celdas x 5 fillers) => {@code regiones=0 producidas=0 servidas=0};</li>
 *   <li>con "yield" por contador: la onda esperaba al cuadro y el cuadro esperaba el lattice de
 *       la onda => <b>ciclo de dependencia</b> => {@code servidas=0/0/0} y -19,8%.</li>
 * </ul>
 *
 * <p><b>LA LECCION</b>: la prioridad no se resuelve con contadores y {@code Thread.sleep}. Se
 * resuelve con una COLA ORDENADA y UN consumidor. Los demas hilos encolan y esperan su futuro;
 * el consumidor drena siempre por prioridad, asi que la ruta critica pasa primero sin bloquear a
 * nadie y sin poder formar ciclos (el consumidor no espera a nadie: solo ejecuta).
 *
 * <p><b>NO ES UN POOL</b>: es UN hilo. La GPU ya estaba serializada por {@code GPU_LOCK}; lo
 * unico que cambia es QUE ORDEN se ejecuta. Con varios consumidores habria que volver a
 * sincronizar y se perderia la prioridad.
 */
public final class OrganelliumGpuDispatcher {

    /** RUTA CRITICA: lo que un chunk esta mirando (el cuadro de una celda). */
    public static final int PRIO_CUADRO = 0;

    /** PREFETCH: el esqueleto (lattices) de las celdas que vienen. Se puede esperar. */
    public static final int PRIO_ESQUELETO = 1;

    /** Todo lo demas (sondas, herramientas, caminos de respaldo). */
    public static final int PRIO_RESTO = 2;

    /** Kill-switch: con `false` vuelve el camino de antes (cada hilo con `GPU_LOCK`). */
    public static final boolean ACTIVO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.gpu.dispatch", "true"));

    /** [DELTA] FLANCO 1: techo de espera por trabajo. Gate `organellium.gpu.dispatch.espera`. */
    private static final long ESPERA_MAX_MS =
            Math.max(1000L, Long.getLong("organellium.gpu.dispatch.espera", 8000L));
    private static final AtomicLong COLGADOS = new AtomicLong();

    private static final int PRIORIDAD_POR_DEFECTO = PRIO_RESTO;

    /** La prioridad del hilo que LLAMA (la elige quien sabe que esta haciendo, no el kernel). */
    private static final ThreadLocal<Integer> PRIORIDAD =
            ThreadLocal.withInitial(() -> PRIORIDAD_POR_DEFECTO);

    private static final PriorityBlockingQueue<Trabajo> COLA = new PriorityBlockingQueue<>();
    private static final AtomicLong SECUENCIA = new AtomicLong();
    private static volatile Thread consumidor;

    private OrganelliumGpuDispatcher() {
    }

    /** Un trabajo con prioridad; a igual prioridad, FIFO por secuencia. (^o^) */
    private static final class Trabajo implements Comparable<Trabajo>, Runnable {
        final int prioridad;
        final long secuencia;
        final Runnable cuerpo;

        Trabajo(int prioridad, long secuencia, Runnable cuerpo) {
            this.prioridad = prioridad;
            this.secuencia = secuencia;
            this.cuerpo = cuerpo;
        }

        @Override
        public int compareTo(Trabajo otro) {
            int porPrioridad = Integer.compare(this.prioridad, otro.prioridad);
            return porPrioridad != 0 ? porPrioridad : Long.compare(this.secuencia, otro.secuencia);
        }

        @Override
        public void run() {
            this.cuerpo.run();
        }
    }

    /** Un solo hilo, daemon: drena la cola para siempre. */
    private static void asegurarConsumidor() {
        if (consumidor != null) {
            return;
        }
        synchronized (OrganelliumGpuDispatcher.class) {
            if (consumidor != null) {
                return;
            }
            Thread t = new Thread(() -> {
                while (true) {
                    try {
                        COLA.take().run();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    } catch (Throwable t2) {
                        // Un trabajo roto no puede matar al consumidor: se traga y sigue.
                        org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                                "[W-GPU disp] trabajo fallo ({}); el consumidor sigue",
                                t2.toString());
                    }
                }
            }, "organellium-gpu-disp");
            t.setDaemon(true);
            // [DELTA] (2026-10-23) Prioridad minima: el despachador solo MANDA trabajo a la GPU.
            // Que el tick del servidor le gane siempre (ver la nota del latido en Corazon.lanzar).
            t.setPriority(Math.max(Thread.MIN_PRIORITY,
                    Integer.getInteger("organellium.gpu.dispatch.prioridad", Thread.MIN_PRIORITY)));
            t.start();
            consumidor = t;
        }
    }

    /**
     * [DELTA] (2026-10-24) El consumidor es el HILO DE FONDO: su trabajo GPU va a la cola de
     * fondo (ver `DfKernels.cola`). La reentrada inline corre en el hilo que llama y NO es
     * fondo (el llamador decide su cola).
     */
    public static boolean esHiloFondo() {
        return consumidor != null && Thread.currentThread() == consumidor;
    }

    /**
     * Ejecuta {@code trabajo} en el consumidor, por prioridad, y espera el resultado.
     *
     * <p>Si el que llama YA es el consumidor (reentrada: un trabajo del despachador pide otro
     * dispatch) se ejecuta INLINE: encolarse a si mismo seria un deadlock.
     */
    public static <T> T ejecutar(int prioridad, java.util.function.Supplier<T> trabajo) {
        if (!ACTIVO || Thread.currentThread() == consumidor) {
            return trabajo.get();
        }
        asegurarConsumidor();
        CompletableFuture<T> futuro = new CompletableFuture<>();
        COLA.add(new Trabajo(prioridad, SECUENCIA.getAndIncrement(), () -> {
            try {
                futuro.complete(trabajo.get());
            } catch (Throwable t) {
                futuro.completeExceptionally(t);
            }
        }));
        try {
            // [DELTA] (2026-10-22) FLANCO: un dispatch colgado NO puede colgar el worldgen.
            // Antes era futuro.get() sin limite: la landmine conocida (clFinish en una cola
            // muerta) dejaba a TODOS los workers esperando para siempre. Ahora: techo de tiempo,
            // se cuenta y se devuelve null (el llamador ya sabe caer a vanilla). (o_O)
            return futuro.get(ESPERA_MAX_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.TimeoutException e) {
            long colgados = COLGADOS.incrementAndGet();
            if (colgados <= 5 || colgados % 20 == 0) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                        "[W-GPU disp] TRABAJO COLGADO >{} ms (prioridad={} cola={} colgados={});"
                                + " se devuelve null y el llamador cae a vanilla",
                        ESPERA_MAX_MS, prioridad, COLA.size(), colgados);
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Marca el hilo actual como RUTA CRITICA (el cuadro). @return la anterior, para restaurar. */
    public static int entrarCuadro() {
        return fijar(PRIO_CUADRO);
    }

    /** Marca el hilo actual como PREFETCH (la onda de esqueletos). @return la anterior. */
    public static int entrarEsqueleto() {
        return fijar(PRIO_ESQUELETO);
    }

    public static void salir(int anterior) {
        PRIORIDAD.set(anterior);
    }

    /** La prioridad con la que debe entrar el proximo dispatch de ESTE hilo. */
    public static int prioridadActual() {
        return PRIORIDAD.get();
    }

    private static int fijar(int valor) {
        int anterior = PRIORIDAD.get();
        PRIORIDAD.set(valor);
        return anterior;
    }

    /** Sonda: cuantos trabajos hay esperando y cuantos cuadros hay en vuelo. */
    public static String resumen() {
        return "colaGpu=" + COLA.size();
    }
}
