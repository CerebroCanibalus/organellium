// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.worldgen.corazon;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-10-23) <b>LA SINCRONIZACION UNIFICADA: una autoridad por celda.</b>
 *
 * <p><b>EL PROBLEMA QUE ARREGLA</b> (medido y leido en el codigo, ver
 * {@code docs/plans/sync-unificada.md}): el estado de una celda vivia en CUATRO estructuras
 * ({@code CorazonListos}, {@code Corazon}, {@code Estado}, {@code CorazonGpuDueno}) y en diez
 * contadores. De ahi salian fallos reales:
 * <ol>
 *   <li>la peticion llega DENTRO del chunk que se esta generando, y producir tarda ~129 ms medidos =>
 *       el primer chunk de cada celda siempre caia a vanilla;</li>
 *   <li>una celda que servia 9 de sus 16 chunks nunca llegaba a {@code n >= 16} =>
 *       {@code cuadros}/{@code sesiones} NO se purgaban nunca (crecimiento lento de memoria);</li>
 *   <li>{@code decididas = FALSE} era pegajoso: una produccion posterior se tiraba;</li>
 *   <li>un modo de fallo silencioso (medido: {@code sin_lattice=1870}, {@code hit=0,00}, 16 chunks de
 *       3364) no dejaba ninguna alarma.</li>
 * </ol>
 *
 * <p><b>LA PIEZA CLAVE ES LA MASCARA DE 16 BITS</b> (un bit por chunk de la celda de 4x4): es lo que
 * expresa "cuanto de esta celda falta", que es justo lo que no se podia ni preguntar con el estado
 * repartido. De ahi salen gratis: la purga correcta, el desperdicio contado y el hit rate por celda.
 *
 * <p><b>REGLA QUE NO SE ROMPE</b>: la CPU nunca espera a la GPU. {@link #pedir} no bloquea y
 * {@link #servir} devuelve al instante; el unico que espera es el hilo del latido.
 */
public final class CeldaSync {

    /** Los estados de una celda. {@code CEDIDA} = todos sus chunks se fueron a vanilla ANTES de publicar. */
    public enum Estado { LIBRE, PEDIDA, EN_COLA, PRODUCIENDO, LISTA, CERRADA, CEDIDA }

    /** Chunks por celda (LADO x LADO; 4x4 = 16 hoy, 8x8 = 64 con B2).
     *
     * <p>[DELTA] (2026-10-26) B2: mascara de 64 bits (`long`) en vez de 16. Con LADO=4 el
     * valor es IDENTICO al de siempre (los 16 bits bajos); con LADO=8 usa los 64.
     */
    public static final int CHUNKS = CorazonCeldas.LADO * CorazonCeldas.LADO;

    private static final long TODOS =
            CHUNKS >= 64 ? -1L : (1L << CHUNKS) - 1L;

    /** Desperdicio contado: celdas producidas que ya no las queria nadie. */
    private static final AtomicLong CEDIDAS = new AtomicLong();
    private static final AtomicLong CREADAS = new AtomicLong();

    private final java.util.concurrent.atomic.AtomicLong necesarios =
            new java.util.concurrent.atomic.AtomicLong(TODOS);
    private final AtomicInteger servidos = new AtomicInteger();
    private final AtomicInteger cedidos = new AtomicInteger();
    private final AtomicLong pedidaEn = new AtomicLong();
    private final AtomicLong publicadaEn = new AtomicLong();
    private volatile long plazoNs = Long.MAX_VALUE;
    private volatile Estado estado = Estado.LIBRE;

    /** [DELTA] El bit de un chunk DENTRO de su celda (0..CHUNKS-1). */
    public static int bit(int chunkX, int chunkZ) {
        return (chunkX & CorazonCeldas.MASCARA)
                | ((chunkZ & CorazonCeldas.MASCARA) << CorazonCeldas.DESPLAZAMIENTO);
    }

    /** [DELTA] Declara interes por un chunk de la celda.
     *
     * @return {@code true} SOLO la primera vez que se pide la celda (=> hay que encolarla).
     *         {@code false} si ese chunk ya se sirvio/cedio o si ya habia interes.
     */
    public synchronized boolean pedir(int bit, long plazo) {
        long m = 1L << bit;
        if ((this.necesarios.get() & m) == 0) {
            return false;             // ese chunk ya se sirvio o se cedio
        }
        if (plazo < this.plazoNs) {
            this.plazoNs = plazo;
        }
        if (this.pedidaEn.get() == 0L) {
            this.pedidaEn.set(System.nanoTime());
            this.estado = Estado.PEDIDA;
            CREADAS.incrementAndGet();
            return true;              // primera vez: hay que encolarla
        }
        return false;
    }

    /** [DELTA] El chunk se sirvio: el estado de la celda lo sabe en el acto. */
    public void servir(int bit) {
        long m = 1L << bit;
        while (true) {
            long v = this.necesarios.get();
            if ((v & m) == 0) {
                return;               // ya estaba servido/cedido (idempotente)
            }
            if (this.necesarios.compareAndSet(v, v & ~m)) {
                break;
            }
        }
        this.servidos.incrementAndGet();
        cerrarSiVacia();
    }

    /** [DELTA] El chunk se fue a vanilla: se apaga su bit. Si se apaga el ULTIMO antes de publicar,
     * la produccion fue puro desperdicio y queda CONTADA ({@code CEDIDA}). */
    public void ceder(int bit) {
        long m = 1L << bit;
        while (true) {
            long v = this.necesarios.get();
            if ((v & m) == 0) {
                return;
            }
            if (this.necesarios.compareAndSet(v, v & ~m)) {
                break;
            }
        }
        this.cedidos.incrementAndGet();
        cerrarSiVacia();
    }

    /** [DELTA] La celda esta publicada: sus chunks ya pueden servirse. */
    public void publicar() {
        if (this.estado == Estado.CEDIDA) {
            return;                   // ya no la queria nadie: no se resucita
        }
        this.publicadaEn.set(System.nanoTime());
        this.estado = Estado.LISTA;
        cerrarSiVacia();
    }

    /** [DELTA] La celda fallo al producirse (sin esqueleto): vuelve a ser pedible. */
    public synchronized void fallar() {
        this.estado = this.necesarios.get() == TODOS ? Estado.LIBRE : Estado.PEDIDA;
        this.pedidaEn.set(0L);
    }

    private void cerrarSiVacia() {
        if (this.necesarios.get() != 0) {
            return;
        }
        if (this.publicadaEn.get() == 0L) {
            if (this.estado != Estado.CEDIDA) {
                this.estado = Estado.CEDIDA;
                CEDIDAS.incrementAndGet();
            }
        } else {
            this.estado = Estado.CERRADA;
        }
    }

    /** [DELTA] Si ya no hay nada que hacer con ella (purga). */
    public boolean cerrada() {
        Estado e = this.estado;
        return e == Estado.CERRADA || e == Estado.CEDIDA;
    }

    /**
     * [DELTA] LA ALARMA DEL FALLO SILENCIOSO: una celda pedida hace mas de {@code limiteNs} y que no
     * se ha publicado ni cerrado es un atasco, y se dice. Antes eso era un contador que crecia sin
     * que nadie lo mirara (medido: 16 chunks servidos de 3364 sin ninguna senal).
     */
    public boolean vencida(long limiteNs) {
        Estado e = this.estado;
        if (e != Estado.PEDIDA && e != Estado.EN_COLA && e != Estado.PRODUCIENDO) {
            return false;
        }
        long t = this.pedidaEn.get();
        return t != 0L && System.nanoTime() - t > limiteNs;
    }

    public long plazoNs() {
        return this.plazoNs;
    }

    public Estado estado() {
        return this.estado;
    }

    public int servidos() {
        return this.servidos.get();
    }

    public int cedidos() {
        return this.cedidos.get();
    }

    public int faltan() {
        return Long.bitCount(this.necesarios.get());
    }

    // ---- contadores globales (para el resumen; no son estado por celda) ----

    public static long celdasCreadas() {
        return CREADAS.get();
    }

    public static long celdasCedidas() {
        return CEDIDAS.get();
    }

    public static String resumen() {
        long creadas = CREADAS.get();
        long cedidas = CEDIDAS.get();
        return "sync[celdas=" + creadas + " cedidasSinPublicar=" + cedidas
                + (creadas == 0 ? "" : " desperdicio=" + (100 * cedidas / creadas) + "%") + "]";
    }
}
