// [DELTA] (2026-10-30) - Module: neoforge
//
// EL DEPOSITO: el almacen unico del mundo y el hilo que lo alimenta.
//
// POR QUE UN HILO Y NO ESCRIBIR EN EL PRODUCTOR: el kombinat produce una celda en el hilo que la
// pide (el del worldgen) y esa celda son 1,57 M de bloques. Volcarlos ahi serian ~20 ms de hilo de
// chunk por celda, o sea justo el lag que Gosplan viene a quitar. El almacen es un destino
// ADICIONAL y **REGENERABLE** (el mundo es determinista): si la cola se llena se TIRA la celda y no
// pasa nada, se recalculara cuando alguien la pida. Por eso `offer` y no `put`: un productor que
// espera por el consumidor es un productor que se ha vuelto sincrono. (o_-)
//
// POR QUE NO HAY DISCO: igual que Almacen. Lo que se pierde al desalojar se regenera. (o_-)
//
// EL FLAG (`organellium.almacen`, ON por defecto): apagado, `publicar` es un `return` y el mod se
// comporta como antes de A2. Es la puerta que pide el plan para una fase que escribe en un sitio
// nuevo. (o_-)
package team.visceral.organellium.worldgen.almacen;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicLong;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;

/**
 * El almacen del mundo, con su hilo de escritura y sus cuentas. Ver la cabecera del fichero.
 */
public final class Deposito {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Almacen");

    /** [DELTA] ON por defecto: A2 es la fase que da datos al almacen. (o_-) */
    private static final boolean ACTIVO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.almacen", "true"));

    /** [DELTA] Presupuesto del almacen. 256 MB = ~21 celdas (una celda = 48 secciones = 12 MB). */
    private static final long PRESUPUESTO_BYTES =
            Long.getLong("organellium.almacen.bytes", 256L << 20);

    /** [DELTA] Celdas en vuelo. Una celda ya esta viva en `est.cuadros`, asi que la cola no es memoria. */
    private static final int COLA_MAX = Integer.getInteger("organellium.almacen.cola", 6);

    private static final AtomicLong ESCRITAS = new AtomicLong();
    private static final AtomicLong DESCARTADAS = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();
    private static final AtomicLong MS_TOTAL = new AtomicLong();
    private static final AtomicLong MS_PEOR = new AtomicLong();

    private static volatile Almacen almacen;
    private static volatile BlockingQueue<OrganelliumCoralEscritura.Cuadro> cola;

    private Deposito() {
    }

    /** [DELTA] Si el enganche esta encendido. (o_-) */
    public static boolean activo() {
        return ACTIVO;
    }

    /** [DELTA] El almacen, creandolo si hace falta. (o_-) */
    public static Almacen almacen() {
        Almacen a = almacen;
        if (a != null) {
            return a;
        }
        synchronized (Deposito.class) {
            if (almacen == null) {
                almacen = new Almacen(PRESUPUESTO_BYTES);
            }
            return almacen;
        }
    }

    /** [DELTA] El almacen SIN crearlo (para la sonda: consultar no arranca nada). (•_•) */
    public static Almacen ver() {
        return almacen;
    }

    /**
     * [DELTA] (GOSPLAN A2) EL ENGANCHE: el cuadro que el kombinat acaba de publicar va TAMBIEN al
     * almacen. Nunca lanza y nunca bloquea: si no cabe en la cola se cuenta y se tira. (o_-)
     */
    public static void publicar(OrganelliumCoralEscritura.Cuadro cuadro) {
        if (!ACTIVO || cuadro == null) {
            return;
        }
        if (!cola().offer(cuadro)) {
            DESCARTADAS.incrementAndGet();
        }
    }

    private static BlockingQueue<OrganelliumCoralEscritura.Cuadro> cola() {
        BlockingQueue<OrganelliumCoralEscritura.Cuadro> c = cola;
        if (c != null) {
            return c;
        }
        synchronized (Deposito.class) {
            if (cola == null) {
                BlockingQueue<OrganelliumCoralEscritura.Cuadro> nueva =
                        new ArrayBlockingQueue<>(Math.max(1, COLA_MAX));
                Thread hilo = new Thread(() -> trabajar(nueva), "Organellium-Almacen");
                hilo.setDaemon(true);
                // Un punto por debajo del normal: el worldgen y el mesher van primero. (o_-)
                hilo.setPriority(Thread.NORM_PRIORITY - 1);
                hilo.start();
                cola = nueva;
            }
            return cola;
        }
    }

    private static void trabajar(BlockingQueue<OrganelliumCoralEscritura.Cuadro> c) {
        while (true) {
            OrganelliumCoralEscritura.Cuadro cuadro;
            try {
                cuadro = c.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            long t0 = System.nanoTime();
            try {
                Voxelizador.volcar(almacen(), cuadro);
                ESCRITAS.incrementAndGet();
            } catch (Throwable t) {
                // [DELTA] NO SE PROPAGA: el almacen es un destino ADICIONAL. Una celda que no se
                // puede volcar no puede tumbar el mundo; se cuenta y se sigue. (o_O)
                long n = FALLOS.incrementAndGet();
                if (n <= 3) {
                    LOGGER.warn("[alm] no se pudo volcar la celda en ({},{},{}): {}",
                            cuadro.startX(), cuadro.startY(), cuadro.startZ(), t.toString());
                }
            }
            long ms = (System.nanoTime() - t0) / 1_000_000L;
            MS_TOTAL.addAndGet(ms);
            MS_PEOR.accumulateAndGet(ms, Math::max);
        }
    }

    /** [DELTA] Celdas volcadas al almacen. (o_-) */
    public static long escritas() {
        return ESCRITAS.get();
    }

    /** [DELTA] Celdas tiradas por cola llena. (o_-) */
    public static long descartadas() {
        return DESCARTADAS.get();
    }

    /** [DELTA] Celdas que no se pudieron volcar (excepcion). (o_-) */
    public static long fallos() {
        return FALLOS.get();
    }

    /** [DELTA] La sonda `[alm]`. Consultar NO crea el almacen ni arranca el hilo. (•_•) */
    public static String resumen() {
        long e = ESCRITAS.get();
        long d = DESCARTADAS.get();
        long f = FALLOS.get();
        double media = e == 0 ? 0.0 : MS_TOTAL.get() / (double) e;
        Almacen a = almacen;
        if (a == null) {
            return String.format("almacen=%s celdas=%d descartadas=%d fallos=%d",
                    ACTIVO ? "on" : "off", e, d, f);
        }
        return String.format("almacen=%s celdas=%d descartadas=%d fallos=%d secciones=%d"
                        + " bytes=%d desalojos=%d ms/celda=%.1f peor=%d",
                ACTIVO ? "on" : "off", e, d, f, a.secciones(), a.bytes(), a.desalojos(),
                media, MS_PEOR.get());
    }
}
