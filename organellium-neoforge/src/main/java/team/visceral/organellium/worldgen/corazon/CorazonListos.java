// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;

/**
 * [DELTA] I2: EL LISTOS (el ready-set) con la <b>politica de ruta critica</b> (el eje D).
 *
 * <p>QUE ES: las celdas que esperan trabajo, y en que ORDEN se toman. Vanilla (y nuestro
 * scheduler viejo) es <b>FIFO</b>: la primera que llega se va primero. Eso no es lo que importa:
 * un chunk de la ruta critica es el que <b>desbloquea a otros</b> (el borde de la ventana que el
 * jugador ya tiene cargado) =&gt; atenderlo primero baja la latencia del servidor <b>sin bajar la
 * tasa</b>.
 *
 * <p>LA POLITICA (por clave, y el desempate es la coordenada =&gt; determinista):
 * <ol>
 *   <li>primero las celdas <b>listas</b> (sus dependencias ya estan: el predicado del llamador);</li>
 *   <li>entre ellas, la <b>mas cercana</b> al punto de interes (el jugador o el spawn);</li>
 *   <li>empate: la coordenada de la celda.</li>
 * </ol>
 *
 * <p>EL KILL SWITCH: {@code organellium.corazon.rutaCritica} (ausente = <b>FALSE</b> =&gt; FIFO,
 * el comportamiento viejo). La regla del proyecto: todo lo nuevo entra apagado.
 */
public final class CorazonListos {

    /** Kill switch (ausente = false: FIFO). */
    public static final boolean RUTA_CRITICA =
            Boolean.parseBoolean(System.getProperty("organellium.corazon.rutaCritica", "false"));

    /**
     * [DELTA] (2026-10-22) LOS METODOS DE ESTA CLASE SON `synchronized`.
     * MEDIDO: `fallos=226944` en una corriDa (ConcurrentModificationException) porque `anadir()`
     * lo llaman los HILOS DE WORLDGEN y `tomar()` el LATIDO: el primero metia en el
     * LinkedHashSet mientras el segundo lo copiaba/ordenaba/iteraba. Es el bucle de trabajo del
     * UNICO productor: cada CME es una ronda perdida. (o_O)
     */
    private final Set<CorazonCeldas.Celda> listos = new LinkedHashSet<>();
    private final Predicate<CorazonCeldas.Celda> dependenciasListas;
    private final boolean rutaCritica;
    /**
     * [DELTA] (2026-10-23) LA SONDA DE LA HAMBRUNA: rondas en las que `tomar()` devolvio null
     * TENIENDO cola. Es el sintoma que delato el fallo del 2026-10-23: `listos=359` y `tomas=4`
     * (el productor mirando una cola llena sin sacar nada) y el coral sirviendo `chunks=0`.
     */
    private static final java.util.concurrent.atomic.AtomicLong HAMBRUNAS =
            new java.util.concurrent.atomic.AtomicLong();

    /** [DELTA] Cuantas rondas se quedaron sin tomar teniendo cola (0 = sano). */
    public static long hambrunas() {
        return HAMBRUNAS.get();
    }

    /**
     * [DELTA] (2026-10-23) EL DATO QUE FALTABA: cuanto le falta al plazo MAS CERCANO de la cola
     * (ms) en el momento de la hambruna. Es lo que separa las dos causas: si es un numero grande
     * (miles de ms) el culpable es el FILTRO DE INERCIA; si es ~0 o negativo y aun asi no tomo,
     * el culpable es otro. Se mide, no se supone. (o_O)
     */
    private static volatile long plazoMin = Long.MAX_VALUE;

    /** [DELTA] Ms que le faltaban al plazo mas cercano en la ultima hambruna (-1 = todos MAX). */
    public static long plazoMinMs() {
        long v = plazoMin;
        return v == Long.MAX_VALUE ? -1 : v / 1_000_000L;
    }

    private int interesX;
    private int interesZ;

    /**
     * [DELTA] (2026-10-23) EL PLAZO POR CELDA (EDF) y la INERCIA. {@code null} = politica vieja.
     *
     * <p>Con plazo: se toma primero la celda que se necesita ANTES, y NO se toma ninguna cuyo plazo
     * este mas alla de {@code leadNs} (inercia: si no hace falta todavia, el latido duerme en vez de
     * gastar CPU). Medido: el productor corria al 184 % de la demanda (3,6 celdas/s contra 1,96) y
     * eso costaba 46 % de un nucleo en un regimen limitado por la DEMANDA.
     */
    private final java.util.function.ToLongFunction<CorazonCeldas.Celda> plazo;

    /** Cuanto antes del plazo se empieza a producir (el lead). */
    private final long leadNs;

    /**
     * @param dependenciasListas dice si las dependencias de la celda ya estan (con la valvula:
     *                           las estructuras en sombra); {@code null} =&gt; todas listas
     */
    public CorazonListos(Predicate<CorazonCeldas.Celda> dependenciasListas) {
        this(dependenciasListas, RUTA_CRITICA);
    }

    /**
     * @param rutaCritica la politica (verdadero = ruta critica; falso = FIFO, el comportamiento
     *                    viejo). El constructor de arriba lo toma del kill switch.
     */
    public CorazonListos(Predicate<CorazonCeldas.Celda> dependenciasListas, boolean rutaCritica) {
        this(dependenciasListas, rutaCritica, null, 0L);
    }

    /**
     * [DELTA] (2026-10-23) Con PLAZO (EDF + inercia). {@code plazo} = cuando se necesita la celda
     * (nanos); {@code leadNs} = cuanto antes se empieza a producir.
     */
    public CorazonListos(Predicate<CorazonCeldas.Celda> dependenciasListas, boolean rutaCritica,
                         java.util.function.ToLongFunction<CorazonCeldas.Celda> plazo,
                         long leadNs) {
        this.dependenciasListas = dependenciasListas;
        this.rutaCritica = rutaCritica;
        this.plazo = plazo;
        this.leadNs = leadNs;
    }

    /** [DELTA] El punto de interes (el jugador, o el spawn): la politica es relativa a el. */
    public synchronized void interes(int chunkX, int chunkZ) {
        this.interesX = chunkX;
        this.interesZ = chunkZ;
    }

    /** [DELTA] Anade celdas (idempotente: una celda esta o no esta). */
    public synchronized void anadir(List<CorazonCeldas.Celda> celdas) {
        this.listos.addAll(celdas);
    }

    public synchronized void anadir(CorazonCeldas.Celda celda) {
        this.listos.add(celda);
    }

    public synchronized int tamano() {
        return this.listos.size();
    }

    public synchronized boolean vacio() {
        return this.listos.isEmpty();
    }

    /** [DELTA] La celda que toca ahora (o {@code null} si no hay). La saca del set. */
    // [DELTA] (2026-11-13) El sort/muestreo se hace FUERA del monitor: con 4 rondas plurales
    // compartiendo el mismo listos, ordenar dentro del lock serializaba los latidos. Snapshot bajo
    // lock (O(n) rapido), orden fuera, y remove con reintento si otra ronda gano la carrera. (o_-)
    public CorazonCeldas.Celda tomar() {
        while (true) {
            java.util.List<CorazonCeldas.Celda> snapshot;
            int ix, iz;
            synchronized (this) {
                if (this.listos.isEmpty()) {
                    return null;
                }
                snapshot = new ArrayList<>(this.listos);
                ix = this.interesX;
                iz = this.interesZ;
            }
            CorazonCeldas.Celda elegida = null;
            if (this.plazo != null) {
                long ahora = System.nanoTime();
                java.util.List<CorazonCeldas.Celda> candidatas = new ArrayList<>();
                for (CorazonCeldas.Celda c : snapshot) {
                    long p = this.plazo.applyAsLong(c);
                    if (p == Long.MAX_VALUE || p - ahora <= this.leadNs) {
                        candidatas.add(c);
                    }
                }
                if (candidatas.isEmpty()) {
                    HAMBRUNAS.incrementAndGet();
                    long minD = Long.MAX_VALUE;
                    for (CorazonCeldas.Celda c : snapshot) {
                        long p = this.plazo.applyAsLong(c);
                        if (p != Long.MAX_VALUE) {
                            minD = Math.min(minD, p - ahora);
                        }
                    }
                    plazoMin = minD;
                    return null;
                }
                candidatas.sort(Comparator
                        .comparingLong(this.plazo)
                        .thenComparingInt(c -> this.dependenciasListas == null
                                || this.dependenciasListas.test(c) ? 0 : 1)
                        .thenComparingInt(c -> CorazonCeldas.distancia(c, ix, iz))
                        .thenComparing(CorazonCeldas.Celda::chunkX)
                        .thenComparing(CorazonCeldas.Celda::chunkZ));
                elegida = candidatas.get(0);
            } else if (this.rutaCritica && this.dependenciasListas != null) {
                java.util.List<CorazonCeldas.Celda> ordenadas = new ArrayList<>(snapshot);
                ordenadas.sort(Comparator
                        .comparingInt((CorazonCeldas.Celda c) ->
                                this.dependenciasListas.test(c) ? 0 : 1)
                        .thenComparingInt(c -> CorazonCeldas.distancia(c, ix, iz))
                        .thenComparing(CorazonCeldas.Celda::chunkX)
                        .thenComparing(CorazonCeldas.Celda::chunkZ));
                elegida = ordenadas.get(0);
            } else {
                // FIFO: el primer elemento insertado (LinkedHashSet preserva orden; el snapshot es copia).
                elegida = snapshot.isEmpty() ? null : snapshot.get(0);
            }
            if (elegida == null) {
                return null;
            }
            synchronized (this) {
                if (this.listos.remove(elegida)) {
                    return elegida;
                }
                // carrera: otra ronda ya la tomo; reintentar con el set actualizado.
            }
        }
    }

    /** [DELTA] Reencola una celda que no se pudo atender (sin perder el orden del resto). */
    public synchronized void devolver(CorazonCeldas.Celda celda) {
        this.listos.add(celda);
    }

    public synchronized void limpiar() {
        this.listos.clear();
    }
}
