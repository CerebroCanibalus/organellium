// [DELTA] (2026-10-31) - Module: neoforge
//
// EL REENSAMBLADOR: las piezas de una celda se juntan aqui en el cliente.
//
// QUE ES: una tabla de celdas a medias. Cada celda que llega por la red entra con un buffer del
// tamano exacto (`largoTotal`) y un contador de piezas recibidas; cuando estan todas, se devuelve
// entera y se mide cuanto tardo.
//
// LOS TRES LIMITES (y por que estan):
//   - MAX_EN_VUELO: una celda a medias ocupa su buffer entero. Un servidor que mande celdas sin
//     parar podria dejar al cliente con cientos de buffers a medias => la memoria del cliente se
//     la come el servidor. Con 8 celdas a la vez el tope son 8 x 4 MB = 32 MB. (o_O)
//   - TIMEOUT: una celda a medias que se pierde (el servidor se cae, la conexion se corta) no
//     puede quedarse ocupando memoria para siempre. A los 30 s se tira y se cuenta. (o_-)
//   - MAX_BYTES_CELDA: el `largoTotal` lo dice el servidor, asi que sin tope un servidor roto
//     pediria 4 GB de un solo paquete. (x_x)
//
// POR QUE NO SE USA EL SPLITTER DE NEOFORGE: el de NeoForge (`GenericPacketSplitter`) parte el
// PAQUETE COMPLETO, no el payload, y solo se inyecta si el otro lado anuncia el canal. Eso obliga
// a enviar la celda entera en un solo `CustomPacketPayload`, que es justo lo que no queremos. Ahi
// el troceado es NUESTRO y el limite lo ponemos nosotros. (o_-)
package team.visceral.organellium.worldgen.sync;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Junta las piezas de las celdas que llegan por la red. Ver la cabecera del fichero.
 */
public final class Reensamblador {

    /** [DELTA] (2026-10-31) Celdas a la vez, como maximo. (o_-) */
    public static final int MAX_EN_VUELO_POR_DEFECTO = 8;

    /** [DELTA] (2026-10-31) Segundos que una celda a medias puede esperar. (o_-) */
    public static final long TIMEOUT_MS_POR_DEFECTO = 30_000L;

    /** El resultado de una celda completa. (o_-) */
    public record Completa(long celda, byte[] datos, long ms) {
    }

    private static final class Estado {
        final byte[] datos;
        final int piezas;
        final boolean[] recibidas;
        int n;
        final long t0;

        Estado(long largoTotal, int piezas, long t0) {
            this.datos = new byte[(int) largoTotal];
            this.piezas = piezas;
            this.recibidas = new boolean[piezas];
            this.t0 = t0;
        }
    }

    private final int maxEnVuelo;
    private final long timeoutMs;
    private final Map<Long, Estado> enVuelo = new LinkedHashMap<>();

    private long piezasRecibidas;
    private long celdasCompletas;
    private long rechazadas;
    private long timeouts;
    private long msReensamblado;

    public Reensamblador() {
        this(MAX_EN_VUELO_POR_DEFECTO, TIMEOUT_MS_POR_DEFECTO);
    }

    public Reensamblador(int maxEnVuelo, long timeoutMs) {
        this.maxEnVuelo = Math.max(1, maxEnVuelo);
        this.timeoutMs = Math.max(1L, timeoutMs);
    }

    /**
     * Mete una pieza. Devuelve la celda COMPLETA si esta ya esta, o {@code null} si todavia faltan
     * piezas (o si la pieza es invalida, que se cuenta).
     */
    public synchronized Completa recibir(CeldaPayload pieza, long ahora) {
        this.piezasRecibidas++;

        int largoTotal = pieza.largoTotal();
        int esperado = CeldaSerializada.piezasDe(largoTotal);
        if (largoTotal <= 0 || largoTotal > CeldaSerializada.MAX_BYTES_CELDA
                || esperado != pieza.piezas()
                || pieza.indice() < 0 || pieza.indice() >= pieza.piezas()
                || pieza.datos().length > CeldaSerializada.TAMANO_PIEZA
                || (long) pieza.indice() * CeldaSerializada.TAMANO_PIEZA + pieza.datos().length > largoTotal) {
            this.rechazadas++;
            return null;
        }

        Estado estado = this.enVuelo.get(pieza.celda());
        if (estado == null) {
            if (this.enVuelo.size() >= this.maxEnVuelo) {
                // Tope de celdas a la vez: el servidor mandara mas luego y el cliente volvera a
                // pedirlas. Se cuenta para que se vea en la sonda. (o_O)
                this.rechazadas++;
                return null;
            }
            estado = new Estado(largoTotal, pieza.piezas(), ahora);
            this.enVuelo.put(pieza.celda(), estado);
        }

        if (!estado.recibidas[pieza.indice()]) {
            estado.recibidas[pieza.indice()] = true;
            estado.n++;
        }
        System.arraycopy(pieza.datos(), 0, estado.datos,
                pieza.indice() * CeldaSerializada.TAMANO_PIEZA, pieza.datos().length);

        if (estado.n < estado.piezas) {
            return null;
        }

        this.enVuelo.remove(pieza.celda());
        this.celdasCompletas++;
        long ms = ahora - estado.t0;
        this.msReensamblado += ms;
        return new Completa(pieza.celda(), estado.datos, ms);
    }

    /**
     * Tira las celdas a medias que han pasado del timeout. Devuelve cuantas se tiraron.
     *
     * <p>Se llama desde el tick del cliente: sin esto, una celda a medias se queda para siempre. (o_-)</p>
     */
    public synchronized int purgar(long ahora) {
        int tiradas = 0;
        var iterator = this.enVuelo.entrySet().iterator();
        while (iterator.hasNext()) {
            Estado estado = iterator.next().getValue();
            if (ahora - estado.t0 > this.timeoutMs) {
                iterator.remove();
                this.timeouts++;
                tiradas++;
            }
        }
        return tiradas;
    }

    /** Celdas a medias ahora mismo. (o_-) */
    public synchronized int enVuelo() {
        return this.enVuelo.size();
    }

    /** Piezas recibidas (contadas, aunque la pieza sea invalida). (o_-) */
    public synchronized long piezasRecibidas() {
        return this.piezasRecibidas;
    }

    /** Celdas reensambladas enteras. (o_-) */
    public synchronized long celdasCompletas() {
        return this.celdasCompletas;
    }

    /** Piezas que se rechazaron por invalidas o por el tope de celdas a la vez. (o_-) */
    public synchronized long rechazadas() {
        return this.rechazadas;
    }

    /** Celdas a medias que se tiraron por timeout. (o_-) */
    public synchronized long timeouts() {
        return this.timeouts;
    }

    /** Milisegundos de reensamblado acumulados (de la primera pieza a la ultima). (o_-) */
    public synchronized long msReensamblado() {
        return this.msReensamblado;
    }

    /** El tope de celdas a la vez (para la sonda). (o_-) */
    public int maxEnVuelo() {
        return this.maxEnVuelo;
    }

    /** El timeout en milisegundos (para la sonda). (o_-) */
    public long timeoutMs() {
        return this.timeoutMs;
    }
}
