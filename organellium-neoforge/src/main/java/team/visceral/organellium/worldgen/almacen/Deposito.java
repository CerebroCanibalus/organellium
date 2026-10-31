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
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.Mips;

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

    /**
     * [DELTA] (GOSPLAN A3) CONSTRUIR EL MIP Y SOLTAR EL NIVEL 0. MEDIDO 30-10: con el paseador a
     * radio 8, el almacen escribio 144 celdas y desalojo 1936 secciones, porque a nivel 0 (12,58 MB
     * por celda) el presupuesto solo da 21 celdas. El nivel 0 no es donde vive el terreno: es un
     * BUFFER DE PASO. En cuanto sus 8 hijos producen el padre de nivel 1, se puede tirar. (o_O)
     */
    private static final boolean MIP =
            !"false".equalsIgnoreCase(System.getProperty("organellium.almacen.mip", "true"));

    private static final AtomicLong ESCRITAS = new AtomicLong();
    private static final AtomicLong DESCARTADAS = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();
    private static final AtomicLong MS_TOTAL = new AtomicLong();
    private static final AtomicLong MS_PEOR = new AtomicLong();
    /** [DELTA] (A3) Secciones de nivel 1 construidas y de nivel 0 liberadas. (o_-) */
    private static final AtomicLong MIPS = new AtomicLong();
    private static final AtomicLong LIBERADAS = new AtomicLong();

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
                // [DELTA] (A3) LAS SECCIONES SE MARCAN LISTAS AL TERMINAR. El almacen las registra
                // ANTES de escribirlas, asi que sin esta marca el mesher puede leerlas a medias y el
                // LOD parpadea con agujeros cada vez que entra una celda. (o_O)
                marcarListas(cuadro);
                if (MIP) {
                    mips(cuadro);
                }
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

    /**
     * [DELTA] (GOSPLAN A3) Construye el nivel 1 de la celda y suelta su nivel 0.
     *
     * <p>Una celda son 64x64x384 bloques = 48 secciones de nivel 0 = 6 de nivel 1 (2x2x2 hijos cada
     * una). El nivel 1 es 8x mas pequeno, asi que 256 MB pasan de 21 celdas a ~170: el radio que el
     * LOD necesita. **El nivel 0 solo se suelta si el padre se construyo con sus OCHO hijos**; si
     * falta alguno se queda, porque tirarlo seria perder terreno que aun no esta en ningun mip.
     * (x_x)</p>
     */
    private static void mips(OrganelliumCoralEscritura.Cuadro cuadro) {
        Almacen a = almacen();

        int sx0 = cuadro.startX() >> 5;
        int sx1 = (cuadro.startX() + cuadro.blocksX() - 1) >> 5;
        int sy0 = cuadro.startY() >> 5;
        int sy1 = (cuadro.startY() + cuadro.blocksY() - 1) >> 5;
        int sz0 = cuadro.startZ() >> 5;
        int sz1 = (cuadro.startZ() + cuadro.blocksZ() - 1) >> 5;

        int completos = 0;
        for (int px = sx0 >> 1; px <= (sx1 >> 1); px++) {
            for (int py = sy0 >> 1; py <= (sy1 >> 1); py++) {
                for (int pz = sz0 >> 1; pz <= (sz1 >> 1); pz++) {
                    // [DELTA] SIN HIJOS NO HAY PADRE: una franja de puro aire no crea su seccion de
                    // nivel 1 (256 KB por nada). Con 384 de alto y terreno en la mitad de abajo,
                    // eran 3 de 6 padres vacios por celda: la mitad del presupuesto en aire. (o_O)
                    if (!algunHijo(a, px, py, pz)) {
                        continue;
                    }
                    LodSeccion padre = a.seccion(1, px, py, pz);
                    if (Mips.reducir(a, padre) == 8) {
                        // [DELTA] (A3) CON LOS OCHO HIJOS, EL PADRE ESTA TERMINADO: se marca para
                        // que el mesher lo pueda leer (ver `LodSeccion.listo`). Antes de esto el
                        // nivel 1 se escribia en trozos y nadie sabia cuando estaba completo. (o_-)
                        padre.marcarListo();
                        completos++;
                    }
                }
            }
        }
        if (completos == 0) {
            return;   // sin padre completo no se tira nada (o_-)
        }

        int liberadas = 0;
        for (int sx = sx0; sx <= sx1; sx++) {
            for (int sy = sy0; sy <= sy1; sy++) {
                for (int sz = sz0; sz <= sz1; sz++) {
                    if (cubreEntera(cuadro, sx, sy, sz) && a.quitar(0, sx, sy, sz)) {
                        liberadas++;
                    }
                }
            }
        }
        MIPS.addAndGet(completos);
        LIBERADAS.addAndGet(liberadas);
    }

    /**
     * [DELTA] (A3) Marca LISTAS las secciones de nivel 0 que el cuadro cubre enteras.
     *
     * <p>Solo las enteras: una seccion a la que le falta una esquina no esta terminada, y decir que
     * si lo esta seria dibujar terreno que no existe. (o_-)</p>
     */
    private static void marcarListas(OrganelliumCoralEscritura.Cuadro cuadro) {
        Almacen a = almacen();

        int sx0 = cuadro.startX() >> 5;
        int sx1 = (cuadro.startX() + cuadro.blocksX() - 1) >> 5;
        int sy0 = cuadro.startY() >> 5;
        int sy1 = (cuadro.startY() + cuadro.blocksY() - 1) >> 5;
        int sz0 = cuadro.startZ() >> 5;
        int sz1 = (cuadro.startZ() + cuadro.blocksZ() - 1) >> 5;

        for (int sx = sx0; sx <= sx1; sx++) {
            for (int sy = sy0; sy <= sy1; sy++) {
                for (int sz = sz0; sz <= sz1; sz++) {
                    if (!cubreEntera(cuadro, sx, sy, sz)) {
                        continue;
                    }
                    LodSeccion s = a.siExiste(0, sx, sy, sz);
                    if (s != null) {
                        s.marcarListo();
                    }
                }
            }
        }
    }

    /** Hay al menos uno de los ocho hijos de nivel 0 de (px,py,pz). (o_-) */
    private static boolean algunHijo(Almacen a, int px, int py, int pz) {
        for (int dx = 0; dx < 2; dx++) {
            for (int dy = 0; dy < 2; dy++) {
                for (int dz = 0; dz < 2; dz++) {
                    if (a.siExiste(0, 2 * px + dx, 2 * py + dy, 2 * pz + dz) != null) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /** El cuadro cubre la seccion (sx,sy,sz) ENTERA (32^3 bloques). (o_-) */
    private static boolean cubreEntera(OrganelliumCoralEscritura.Cuadro c,
                                       int sx, int sy, int sz) {
        int x0 = sx << 5;
        int y0 = sy << 5;
        int z0 = sz << 5;
        return c.startX() <= x0 && c.startX() + c.blocksX() >= x0 + LodSeccion.LADO
                && c.startY() <= y0 && c.startY() + c.blocksY() >= y0 + LodSeccion.LADO
                && c.startZ() <= z0 && c.startZ() + c.blocksZ() >= z0 + LodSeccion.LADO;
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
                        + " bytes=%d desalojos=%d mips=%d nivel0=%d ms/celda=%.1f peor=%d",
                ACTIVO ? "on" : "off", e, d, f, a.secciones(), a.bytes(), a.desalojos(),
                MIPS.get(), LIBERADAS.get(), media, MS_PEOR.get());
    }
}
