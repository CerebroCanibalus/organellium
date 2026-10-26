// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * [DELTA] I3: EL CORAZON. <b>Ordena y posee; no ejecuta trabajo de fases.</b>
 *
 * <p>QUE HACE UN PASO ({@link #paso()}):
 * <ol>
 *   <li>mira los <b>pendientes</b> (las celdas que ya se pidieron): si el dueno ya las tiene, se
 *       ENTREGAN (no vuelven a la cola);</li>
 *   <li>si no, toma la siguiente del {@link CorazonListos} (la politica del eje D);</li>
 *   <li>si el dueno no la tiene: se la <b>PIDE</b> y se apunta como pendiente (la CPU NO espera:
 *       ese es el fallo del camino GPU viejo);</li>
 *   <li>si la tiene: se <b>ENTREGA</b> (una vez, y nunca dos).</li>
 * </ol>
 *
 * <p>LOS TRES TIEMPOS QUE EL CORAZON NO PAGA (y que el pipeline viejo pagaba): <b>la puerta</b>
 * (no hay productor: el bucle es el productor), <b>la cola</b> (no se reencola) y <b>la espera</b>
 * (nunca se bloquea por la GPU).
 *
 * <p>EL DUENO es una interfaz (no la GPU directamente) =&gt; el Corazon se puede probar <b>sin
 * GPU</b>, y con la GPU apagada funciona igual (pide, y las celdas se quedan pendientes).
 */
public final class Corazon {

    /** [DELTA] Fallos del latido (si sube: el hilo se salvo, pero algo esta mal). */
    private static final java.util.concurrent.atomic.AtomicLong FALLOS =
            new java.util.concurrent.atomic.AtomicLong();

    /** [DELTA] Fallos acumulados del latido (para el resumen). */
    public static long fallos() {
        return FALLOS.get();
    }

    /** [DELTA] El dueno del trabajo (la GPU en produccion, un doble en las puertas). */
    public interface Dueno {
        /** Si la celda ya esta producida (NO bloquea). */
        boolean tiene(CorazonCeldas.Celda celda);

        /** Pide la produccion (fire-and-forget: NO espera). */
        void pedir(CorazonCeldas.Celda celda);
    }

    /** [DELTA] Que paso en un paso del latido. */
    public enum Resultado {
        SIN_TRABAJO, PEDIDA, ENTREGADA
    }

    private final CorazonListos listos;
    private final Dueno dueno;
    private final Consumer<CorazonCeldas.Celda> entrega;
    /** [DELTA] CME-safe: se sincroniza y se itera sobre fotos (ver paso()). (mu_mu) */
    private final Set<CorazonCeldas.Celda> pendientes =
            java.util.Collections.synchronizedSet(new LinkedHashSet<>());
    private final Set<CorazonCeldas.Celda> entregadas =
            java.util.Collections.synchronizedSet(new LinkedHashSet<>());
    /**
     * [DELTA] (2026-10-23) Tope de PENDIENTES. Es un presupuesto de memoria y de tiempo: cada
     * ronda recorre la lista entera, asi que su tamano es el coste del latido. 64 cubre de sobra
     * el working set de una ventana de pregen (la onda pide 8 celdas por lote).
     */
    private static final int MAX_POR_RONDA =
            Math.max(4, Integer.getInteger("organellium.corazon.porRonda", 32));

    /** [DELTA] Apodo historico del gate: mismo valor, nombre nuevo. */
    private static final int MAX_PENDIENTES = MAX_POR_RONDA;

    /** [DELTA] Celdas descartadas del tope (sonda: si sube, el productor va por detras). */
    private long descartadas;

    public long descartadas() {
        return this.descartadas;
    }

    private int pedidas;
    private int entregas;

    public Corazon(CorazonListos listos, Dueno dueno, Consumer<CorazonCeldas.Celda> entrega) {
        this.listos = listos;
        this.dueno = dueno;
        this.entrega = entrega;
    }

    /**
     * [DELTA] (2026-10-26) FLUSH del straddle: cuando no queda trabajo, el productor tiene que
     * COSECHAR la ultima celda que dejo sembrada. Sin esto, con el pipeline de dos celdas la
     * ultima nunca se publica y su chunk espera para siempre.
     */
    private volatile Runnable flush;

    public void setFlush(Runnable flush) {
        this.flush = flush;
    }

    /** [DELTA] (2026-10-26) Cosecha lo que quedara sembrado (lo llama la ronda al quedarse sin trabajo). */
    public void flush() {
        Runnable f = this.flush;
        if (f != null) {
            f.run();
        }
    }

    /** [DELTA] Un paso del latido. */
    public Resultado paso() {        // 1. los pendientes: si el dueno ya los tiene, se entregan.
        // [DELTA] (2026-10-22) INSTANTANEA, NO ITERADOR VIVO. MEDIDO: ConcurrentModificationException
        // en el latido (fallos=2/3 por corrida) y la correlacion es total: r3 con fallos=0 sirvio
        // 351 chunks (50,3 ch/s) y r1/r2 con fallos sirvieron 0-16. La entrega corre codigo de
        // usuario (`entrega.accept`) y `tiene()` toca la sesion, asi que el conjunto se muta por
        // otros caminos: con iterador vivo eso revienta la ronda. Con una foto, inmune. (o_O)
        // [DELTA] (2026-10-23) PRESUPUESTO POR RONDA, no tope de lista.
        // MEDIDO: el tope de 64 tiraba celdas EN VUELO (`descartadas=288`) y el coral servia
        // `chunks=48` en una rep y 2535 en otra (binario). El coste O(n^2) no venia de tener
        // muchas pendientes, sino de revisarlas TODAS en cada ronda. Ahora: se revisan como mucho
        // MAX_POR_RONDA y las que no maduraron ROTAN al final (no se pierde ninguna, no hay
        // inanicion, y la ronda cuesta siempre lo mismo). (⌒‿⌒)
        java.util.List<CorazonCeldas.Celda> foto;
        synchronized (this.pendientes) {
            foto = new java.util.ArrayList<>(this.pendientes);
        }
        java.util.List<CorazonCeldas.Celda> rotar = new java.util.ArrayList<>(MAX_POR_RONDA);
        int revisadas = 0;
        for (CorazonCeldas.Celda c : foto) {
            if (revisadas++ >= MAX_POR_RONDA) {
                break;
            }
            if (this.dueno.tiene(c)) {
                this.pendientes.remove(c);
                entregar(c);
                return Resultado.ENTREGADA;
            }
            // [DELTA] (2026-10-26) RE-PEDIR lo no maduro (cura del stall medido: 96 pedidas,
            // 9 entregas, 87 celdas perdidas para siempre). La lattice se puede perder de tres
            // formas (onda antes de `prepare`, descarte por cola llena, desalojo del mapa) y
            // `pedir` corria UNA vez por celda: lo perdido no volvia jamas (y `pedidas` del
            // enganche impide re-encolar). Re-pedir es idempotente y barato (containsKey):
            // solo re-encola lo que de verdad falta. Sin esto, un arranque en frio condena
            // celdas para toda la corrida.
            this.dueno.pedir(c);
            rotar.add(c);
        }
        if (!rotar.isEmpty()) {
            synchronized (this.pendientes) {
                for (CorazonCeldas.Celda c : rotar) {
                    if (this.pendientes.remove(c)) {
                        this.pendientes.add(c); // al final: la proxima ronda empieza por otras
                    }
                }
            }
        }
        // 2. la siguiente de la cola (la politica del eje D).
        CorazonCeldas.Celda celda = this.listos.tomar();
        if (celda == null) {
            return Resultado.SIN_TRABAJO;
        }
        // 3. o se pide (y queda pendiente) o se entrega.
        if (!this.dueno.tiene(celda)) {
            this.dueno.pedir(celda);
            // [DELTA] (2026-10-23) TOPE: los pendientes que no maduran se DESCARTAN.
            // Sin tope, el latido recorre una lista que crece sin fin (O(n^2) sobre el mismo
            // hilo) y deja de producir: medido sin_lattice=1.1M y servidas=57. Con el tope, la
            // ronda es O(MAX_PENDIENTES) y una celda descartada se vuelve a pedir si alguien la
            // pide otra vez (no se pierde nada: el interes la re-encola). (•_•)
            this.pendientes.add(celda);
            this.pedidas++;
            return Resultado.PEDIDA;
        }
        entregar(celda);
        return Resultado.ENTREGADA;
    }

    private void entregar(CorazonCeldas.Celda celda) {
        if (!this.entregadas.add(celda)) {
            return;   // ya se entrego: una celda se entrega UNA vez
        }
        this.entregas++;
        this.entrega.accept(celda);
    }

    /** [DELTA] La cola (para anadir celdas y para la politica). */
    public CorazonListos listos() {
        return this.listos;
    }

    public int pendientes() {
        return this.pendientes.size();
    }

    public int entregadas() {
        return this.entregas;
    }

    public int pedidas() {
        return this.pedidas;
    }

    public boolean terminado() {
        return this.listos.vacio() && this.pendientes.isEmpty();
    }

    /** [DELTA] El numero de rondas (kill switch; ausente = 1 = el comportamiento viejo). */
    public static int rondas() {
        int n = Integer.getInteger("organellium.corazon.rondas", 1);
        return Math.max(1, n);
    }

    /**
     * [DELTA] I3: UNA RONDA. Un bucle de trabajo: pide, entrega y duerme cuando no hay nada.
     * <b>Sin productor y sin cola</b>: si no hay trabajo, no gira (park).
     */
    public static final class CorazonRonda implements Runnable {

        private final Corazon corazon;
        private final long esperaNanos;
        private volatile boolean vivo = true;
        private volatile long pasos;

        public CorazonRonda(Corazon corazon, long esperaNanos) {
            this.corazon = corazon;
            this.esperaNanos = Math.max(100_000L, esperaNanos);
        }

        public void parar() {
            this.vivo = false;
        }

        public long pasos() {
            return this.pasos;
        }

        /** El cuerpo de una ronda (extraido para poder blindarlo). */
        private void paso0() {
            Resultado r = this.corazon.paso();
            this.pasos++;
            if (r == Resultado.SIN_TRABAJO) {
                // [DELTA] (2026-10-26) FLUSH DEL STRADDLE: no queda nada que entregar, asi que el
                // productor cosecha la celda que dejo sembrada. Es el UNICO sitio donde se puede
                // hacer sin bloquear la ruta critica: aqui la cola esta vacia por definicion.
                this.corazon.flush();
                // EVENTO, no polling: si no hay nada, el hilo duerme (nunca gira en vacio).
                java.util.concurrent.locks.LockSupport.parkNanos(this.esperaNanos);
            }
        }

        @Override
        public void run() {
            while (this.vivo) {
                // [DELTA] (2026-10-22) UNA EXCEPCION NO PUEDE MATAR EL LATIDO.
                // MEDIDO (2 reps, mismo build): B r1 sirvio 360 chunks y B r2 CERO con
                // `pedidas=3 rondas=1` => la hebra moria a la tercera toma y el mundo entero se
                // quedaba sin productor (todas las celdas a vanilla, silencio total). El bucle no
                // tenia try/catch: cualquier fallo en `paso()` (pedir el esqueleto, montar una
                // sesion) se llevaba por delante al UNICO productor. (o_O)
                try {
                    paso0();
                } catch (Throwable t) {
                    long n = FALLOS.incrementAndGet();
                    if (n <= 5 || n % 20 == 0) {
                        org.slf4j.LoggerFactory.getLogger("Organellium/Corazon").error(
                                "[Corazon] el latido fallo ({}); el hilo SIGUE (fallos={})",
                                t.toString(), n);
                    }
                }
            }
        }

        /** [DELTA] Las N rondas del Corazon (el eje A): cada una con el MISMO Corazon. */
        public static List<Thread> lanzar(Corazon corazon, long esperaNanos) {
            int n = rondas();
            java.util.List<Thread> hilos = new java.util.ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                CorazonRonda ronda = new CorazonRonda(corazon, esperaNanos);
                Thread t = Thread.ofPlatform()
                        .name("organellium-corazon-" + i)
                        .daemon(true)
                        .unstarted(ronda);
                // [DELTA] (2026-10-23) EL LATIDO VA EN PRIORIDAD MINIMA.
                // POR QUE (medido en live con el pipeline residente): las celdas cuestan 66-207 ms
                // de CPU (rinon 20-112 + tabla 17-56 + reglas) y son RAFAGAS de un hilo; con 6
                // nucleos y el tick del servidor compitiendo, el MSPT p50 sube +250 %. El coral
                // puede esperar: si el cuadro no esta, vanilla rellena (la CPU nunca espera a la GPU
                // ni al reves). El tick NO puede esperar. (⌒‿⌒)
                t.setPriority(Math.max(Thread.MIN_PRIORITY,
                        Integer.getInteger("organellium.corazon.prioridad", Thread.MIN_PRIORITY)));
                hilos.add(t);
                t.start();
            }
            return hilos;
        }
    }
}
