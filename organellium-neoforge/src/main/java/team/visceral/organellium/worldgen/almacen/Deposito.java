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
import team.visceral.organellium.worldgen.features.ArbolesAlmacen;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.Mips;
import team.visceral.organellium.worldgen.lod.NivelesLod;

/**
 * El almacen del mundo, con su hilo de escritura y sus cuentas. Ver la cabecera del fichero.
 */
public final class Deposito {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-Almacen");

    /** [DELTA] ON por defecto: A2 es la fase que da datos al almacen. (o_-) */
    private static final boolean ACTIVO =
            !"false".equalsIgnoreCase(System.getProperty("organellium.almacen", "true"));

    /**
     * [DELTA] Presupuesto del almacen.
     *
     * <p>[DELTA] (2026-10-31, M1) **512 MB** (era 256). Con la seccion paletizada (~66 KB en vez de
     * 256 KB) 512 MB dan MUCHAS mas secciones que los 256 de antes: el presupuesto sube 2x y el
     * coste por seccion baja ~4x, o sea ~8x mas terreno en RAM por el doble de presupuesto.</p>
     *
     * <p>Y cabe de sobra: el cliente arranca con `-Xmx4G` (kts), asi que 512 MB son el 12 % del
     * heap. MEDIDO 31-10: el coste real por celda era 0,85 MB (nivel 1) y ~2 MB (nivel 0), no los
     * 12,58 MB teoricos (las secciones de aire no se crean). (o_-)</p>
     */
    private static final long PRESUPUESTO_BYTES =
            Long.getLong("organellium.almacen.bytes", 512L << 20);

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

    /**
     * [DELTA] (A3) Nivel maximo de la cadena de mips. 2 = secciones de 128 bloques con 4 bloques por
     * voxel (16x menos geometria que el nivel 0). Es la palanca para dibujar LEJOS: la arena son
     * 16 MB y a nivel 1 solo caben ~20 columnas. (o_-)
     *
     * <p>[DELTA] (2026-10-31) EL TOPE ES EL MISMO QUE EL DEL LOD ({@link NivelesLod#MAX}). Si esta
     * cadena para en el 2 y el LOD pide el 4, el arbol sube al padre y no se ve nada nuevo: los dos
     * numeros tienen que ir juntos, y por eso el tope se lee de la clase comun y no se escribe a
     * mano aqui. (x_x)</p>
     */
    private static final int NIVEL_MAX =
            Math.max(1, Math.min(NivelesLod.MAX,
                    Integer.getInteger("organellium.almacen.nivel.max", 2)));

    private static final AtomicLong ESCRITAS = new AtomicLong();
    private static final AtomicLong DESCARTADAS = new AtomicLong();
    private static final AtomicLong FALLOS = new AtomicLong();
    private static final AtomicLong MS_TOTAL = new AtomicLong();
    private static final AtomicLong MS_PEOR = new AtomicLong();
    /** [DELTA] (A3) Secciones de nivel 1 construidas y de nivel 0 liberadas. (o_-) */
    private static final AtomicLong MIPS = new AtomicLong();
    private static final AtomicLong LIBERADAS = new AtomicLong();

    /**
     * [DELTA] (2026-10-30) Secciones de nivel 0 que NO se tiraron porque el LOD las esta dibujando.
     * Sin este numero, "el nivel 0 no esta" y "el pedido no llega" se ven igual en el log. (o_-)
     */
    private static final AtomicLong CONSERVADAS = new AtomicLong();

    private static volatile Almacen almacen;
    private static volatile BlockingQueue<Entrada> cola;

    /**
     * [DELTA] (2026-10-31) LO QUE ENTRA AL HILO ESCRITOR: la celda y de donde viene.
     *
     * <p>El `deRed` dice si la celda ha llegado por la red (el cliente) o la ha producido el
     * kombinat (el servidor). La diferencia NO es el volcado (los dos hacen lo mismo): es que la
     * del servidor tiene que avisar al sincronizador para que la mande a los jugadores que la han
     * pedido, y la del cliente no (aqui no hay nadie a quien mandarla). (o_-)</p>
     */
    private record Entrada(OrganelliumCoralEscritura.Cuadro cuadro, boolean deRed) {
    }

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
        if (!cola().offer(new Entrada(cuadro, false))) {
            DESCARTADAS.incrementAndGet();
        }
    }

    /**
     * [DELTA] (2026-10-31) LA CELDA HA LLEGADO POR LA RED (el cliente).
     *
     * <p>Es la MISMA via que `publicar` (el mismo hilo escritor, el mismo volcado y el mismo mip),
     * pero sin el aviso al sincronizador: en el cliente no hay jugadores a quien mandarle la
     * celda. Por esto el cliente tiene tambien los MIPS (niveles 1 y 2) y no solo el nivel 0: sin
     * ellos el LOD no tendria donde dibujar lejos. (o_-)</p>
     */
    public static void recibir(OrganelliumCoralEscritura.Cuadro cuadro) {
        if (!ACTIVO || cuadro == null) {
            return;
        }
        if (!cola().offer(new Entrada(cuadro, true))) {
            DESCARTADAS.incrementAndGet();
        }
    }

    private static BlockingQueue<Entrada> cola() {
        BlockingQueue<Entrada> c = cola;
        if (c != null) {
            return c;
        }
        synchronized (Deposito.class) {
            if (cola == null) {
                BlockingQueue<Entrada> nueva =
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

    private static void trabajar(BlockingQueue<Entrada> c) {
        while (true) {
            Entrada entrada;
            try {
                entrada = c.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            OrganelliumCoralEscritura.Cuadro cuadro = entrada.cuadro();
            long t0 = System.nanoTime();
            try {
                Voxelizador.volcar(almacen(), cuadro);
                // [DELTA] (2026-10-31, A5) LOS ARBOLES, AQUI Y NO DESPUES: la seccion ya esta
                // registrada y todavia NO esta marcada `listo()`, asi que nadie la esta leyendo. Un
                // arbol escrito despues reabriria la landmine 55 (el mip y el mesher la leen desde
                // otro hilo). La pieza va APAGADA por defecto: `-Dorganellium.arboles.almacen=true`.
                // (o_-)
                ArbolesAlmacen.plantarCelda(almacen(), cuadro.startX(), cuadro.startZ());
                // [DELTA] (A3) LAS SECCIONES SE MARCAN LISTAS AL TERMINAR. El almacen las registra
                // ANTES de escribirlas, asi que sin esta marca el mesher puede leerlas a medias y el
                // LOD parpadea con agujeros cada vez que entra una celda. (o_O)
                marcarListas(cuadro);
                if (MIP) {
                    mips(cuadro);
                }
                // [DELTA] (2026-10-31) LA CELLA PRODUCIDA SE ANUNCIA: si algun jugador la habia
                // pedido por la red, el servidor se la manda. En single-player la tabla de jugadores
                // esta vacia y esto es un `return` (cero coste). (o_-)
                if (!entrada.deRed()) {
                    team.visceral.organellium.worldgen.sync.SincronizadorLod.publicarCelda(cuadro);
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
                    // [DELTA] (A3) Y AUSENTE **ES AIRE**, no "no esta listo". MEDIDO 30-10: exigir
                    // los ocho hijos hacia que la banda de nivel 1 que cubre la SUPERFICIE no
                    // existiera cuando el terreno acaba a media altura (el hijo de arriba es todo
                    // aire y no se crea) => el LOD perdia la tapa del terreno en esas celdas.
                    // Dentro de una celda los hijos los escribe el MISMO volcado, asi que aqui
                    // "no existe" solo puede significar "es aire". (x_x)
                    if (!hijosListos(a, 0, px, py, pz, 1)) {
                        continue;
                    }
                    LodSeccion padre = a.seccion(1, px, py, pz);
                    Mips.reducir(a, padre);
                    // [DELTA] (A3) CON LOS OCHO HIJOS, EL PADRE ESTA TERMINADO: se marca para
                    // que el mesher lo pueda leer (ver `LodSeccion.listo`). Antes de esto el
                    // nivel 1 se escribia en trozos y nadie sabia cuando estaba completo. (o_-)
                    padre.marcarListo();
                    completos++;
                    // [DELTA] (A3) Y AL TERMINAR UNO, SUBIR: el nivel 2 solo se intenta cuando
                    // un nivel 1 se completo, no en cada celda. Asi el coste es de UNA llamada
                    // por celda y no de tres, y el nivel 2 existe justo cuando ya hay 2x2
                    // celdas hechas (que es cuando sirve para dibujar mas lejos). (o_-)
                    subir(a, padre);
                }
            }
        }
        if (completos == 0) {
            return;   // sin padre completo no se tira nada (o_-)
        }

        int liberadas = 0;
        int conservadas = 0;
        for (int sx = sx0; sx <= sx1; sx++) {
            for (int sy = sy0; sy <= sy1; sy++) {
                for (int sz = sz0; sz <= sz1; sz++) {
                    if (!cubreEntera(cuadro, sx, sy, sz)) {
                        continue;
                    }
                    // [DELTA] (2026-10-30) EL NIVEL 0 NO SE TIRA DONDE EL LOD LO DIBUJA. La seccion
                    // de nivel 0 mide 32 bloques y la celda 64, asi que su celda es `sx >> 1`. Solo
                    // se conserva lo PEDIDO (la corona entre los chunks y el radio del LOD): un radio
                    // alrededor del jugador seria 12,58 MB por celda para dibujar lo que los chunks
                    // ya cubren. Sin pedido, esto se comporta como siempre. (⌒‿⌒)
                    if (PedidoLod.pedida(sx >> 1, sz >> 1)) {
                        conservadas++;
                        continue;
                    }
                    if (a.quitar(0, sx, sy, sz)) {
                        liberadas++;
                    }
                }
            }
        }
        MIPS.addAndGet(completos);
        LIBERADAS.addAndGet(liberadas);
        CONSERVADAS.addAndGet(conservadas);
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

    /**
     * [DELTA] (A3) Sube la cadena de mips desde una seccion recien completada.
     *
     * <p>POR QUE NO SE HACE EN UN BUCLE SOBRE TODOS LOS NIVELES: cada `Mips.reducir` recorre 32^3
     * voxels por cada uno de sus ocho hijos, asi que intentarlo en cada celda para los tres niveles
     * triplicaria el coste del volcado (medido: 47 ms/celda) para producir padres que casi siempre
     * estan incompletos. Aqui solo se sube cuando algo ACABA de completarse, que es cuando el padre
     * puede cambiar de estado. (o_O)</p>
     */
    private static void subir(Almacen a, LodSeccion hijo) {
        LodSeccion actual = hijo;

        for (int nivel = hijo.lvl() + 1; nivel <= NIVEL_MAX; nivel++) {
            int px = actual.sx() >> 1;
            int py = actual.sy() >> 1;
            int pz = actual.sz() >> 1;

            // [DELTA] SIN LOS HIJOS SUFICIENTES NO SE CREA EL PADRE. Una seccion son 256 KB aunque
            // este medio vacia: crearla "por si acaso" en cada nivel duplicaba el almacen con
            // secciones que no se pueden dibujar. Aqui se exige que existan al menos CUATRO de los
            // ocho (el padre abarca 2x2 celdas: con menos seria una seccion casi vacia dibujada a
            // 1.000 bloques) y que los que existen esten terminados. (o_O)
            if (!hijosListos(a, nivel - 1, px, py, pz, 4)) {
                return;
            }

            LodSeccion padre = a.seccion(nivel, px, py, pz);
            Mips.reducir(a, padre);
            padre.marcarListo();
            actual = padre;
        }
    }

    /**
     * Estan los hijos de nivel {@code nivel} de (px,py,pz) en condiciones de construir el padre?
     *
     * <p>Dos condiciones, y las dos tienen motivo medido:</p>
     * <ul>
     *   <li><b>Los que existen estan TERMINADOS.</b> Un hijo a medio escribir daria un padre con
     *       terreno inventado y el padre se marcaria terminado. El unico que escribe es el hilo del
     *       deposito, asi que la marca es fiable.</li>
     *   <li><b>Al menos {@code minExistentes} existen.</b> Un hijo AUSENTE se trata como AIRE
     *       ({@code Mips.reducir} ya lo hace), pero ausente tambien puede significar "todavia no
     *       producido" cuando el padre abarca varias celdas: por eso el nivel 1 exige 1 (los ocho
     *       hijos son de la MISMA celda, escritos en el mismo volcado) y los niveles 2+ exigen 4 (el
     *       padre abarca 2x2 celdas y no queremos dibujar una seccion casi vacia a 1.000 bloques).</li>
     * </ul>
     */
    private static boolean hijosListos(Almacen a, int nivel, int px, int py, int pz, int minExistentes) {
        int existen = 0;

        for (int dx = 0; dx < 2; dx++) {
            for (int dy = 0; dy < 2; dy++) {
                for (int dz = 0; dz < 2; dz++) {
                    LodSeccion h = a.siExiste(nivel, 2 * px + dx, 2 * py + dy, 2 * pz + dz);

                    if (h == null) {
                        continue;   // ausente = aire (o aun no producido: lo decide minExistentes)
                    }

                    if (!h.listo()) {
                        return false;
                    }

                    existen++;
                }
            }
        }

        return existen >= minExistentes;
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
                        + " bytes=%d desalojos=%d mips=%d nivel0=%d conservadas=%d pedidas=%d"
                        + " ms/celda=%.1f peor=%d %s",
                ACTIVO ? "on" : "off", e, d, f, a.secciones(), a.bytes(), a.desalojos(),
                MIPS.get(), LIBERADAS.get(), CONSERVADAS.get(), PedidoLod.cuantas(),
                media, MS_PEOR.get(), ArbolesAlmacen.report());
    }
}
