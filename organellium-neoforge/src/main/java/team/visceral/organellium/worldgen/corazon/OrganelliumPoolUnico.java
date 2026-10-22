// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * [DELTA] I0: <b>UN SOLO DUENO DEL FILL</b> (el eje C, en su forma de CPU).
 *
 * <p>EL PROBLEMA (medido en el proyecto): con el motor encendido habia <b>dos</b> pools de fill
 * (el `Worker-Main` de vanilla y el `organellium-worldgen` del offloader) sobre <b>6 cores</b>
 * =&gt; sobre-suscripcion y `cores_avg` por encima del tope. Con el coral el fill lo hace la GPU,
 * asi que el pool de la CPU <b>no tiene nada que hacer</b>: el unico trabajo de CPU que queda es
 * el de vanilla (biomas, features, luz).
 *
 * <p>LA REGLA (I0): <b>un solo dueno del fill</b>:
 * <ul>
 *   <li>motor <b>coral</b> =&gt; el dueno es la GPU =&gt; el offloader de fases queda <b>APAGADO</b>
 *       (no hay dos pools compitiendo por los mismos cores);</li>
 *   <li>motor <b>cpu</b> =&gt; el dueno es el pool de la CPU, y si el flag
 *       {@code organellium.corazon.poolUnico} esta encendido, el offloader y el resto usan
 *       <b>la misma instancia</b> con el tope de hilos acordado.</li>
 * </ul>
 *
 * <p>LOS HILOS: el tope es {@code min(availableProcessors, 6)} (el acuerdo del General:
 * {@code -XX:ActiveProcessorCount=6}). Un pool de mas hilos que cores no acelera nada: solo
 * cambia "esperar un core" por "esperar el planificador".
 */
public final class OrganelliumPoolUnico {

    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU");

    /** El interruptor (ausente = false: cada cual con su pool, el comportamiento viejo). */
    public static final boolean UN_POOL =
            Boolean.parseBoolean(System.getProperty("organellium.corazon.poolUnico", "false"));

    /** El tope de hilos acordado (el General midio con el tope en 6). */
    public static final int TOPE = 6;

    private static volatile ExecutorService pool;
    private static final AtomicInteger creados = new AtomicInteger();

    private OrganelliumPoolUnico() {
    }

    /** [DELTA] Los hilos del pool: el tope acordado, nunca mas que los cores reales. */
    public static int hilos() {
        return Math.max(1, Math.min(TOPE, Runtime.getRuntime().availableProcessors()));
    }

    /** [DELTA] EL pool (uno solo para todo el que lo pida). */
    public static ExecutorService ejecutor() {
        ExecutorService p = pool;
        if (p != null) {
            return p;
        }
        synchronized (OrganelliumPoolUnico.class) {
            if (pool == null) {
                ThreadFactory fabrica = r -> {
                    Thread t = new Thread(r, "organellium-fill-" + creados.incrementAndGet());
                    t.setDaemon(true);
                    t.setPriority(Thread.NORM_PRIORITY);
                    return t;
                };
                pool = Executors.newFixedThreadPool(hilos(), fabrica);
                LOGGER.info("[W-GPU coral] I0: un solo pool de fill con {} hilos", hilos());
            }
            return pool;
        }
    }

    /**
     * [DELTA] Si el offloader de fases tiene que quedarse apagado: con el motor coral el fill es
     * de la GPU =&gt; el pool de la CPU no rellena =&gt; encenderlo seria el segundo dueno.
     */
    public static boolean offloaderApagado(boolean motorCoral) {
        return motorCoral;
    }

    /** [DELTA] El pool que tiene que usar el offloader (el unico si el flag esta encendido). */
    public static ExecutorService ejecutorDelOffloader(ExecutorService propio) {
        return UN_POOL ? ejecutor() : propio;
    }

    /** [DELTA] El estado para la sonda (una linea). */
    public static String resumen() {
        return "poolUnico=" + UN_POOL + " hilos=" + hilos()
                + (pool == null ? " creado=no" : " creado=si");
    }
}
