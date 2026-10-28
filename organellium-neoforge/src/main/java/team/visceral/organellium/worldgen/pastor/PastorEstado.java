// [DELTA] (2026-10-27) ADR-0020 / pastoreo-total P1. Estado por chunk del PASTOR: status ya
// hecho y vuelo (claim) por clave. Un SOLO escritor de status por chunk, garantizado por
// `reclamar` (CAS logico -1 -> objetivo): el que gana conduce, los demas sueltan. Puro Java,
// sin imports de Minecraft. (o_O)
package team.visceral.organellium.worldgen.pastor;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class PastorEstado {

    /**
     * Celda de un chunk. `status` solo avanza (nunca retrocede) y `enVuelo` es el candado del
     * vuelo: -1 = nadie conduce. (mu_mu)
     */
    private static final class Celda {

        /** Ultimo status COMPLETADO de este chunk. Volatil: lo leen todos, lo escribe uno. (^o^) */
        private volatile int status;

        /** Status reclamado por el unico dueno del vuelo; -1 = libre. (o_O) */
        private final AtomicInteger enVuelo = new AtomicInteger(-1);

        Celda(int status) {
            this.status = status;
        }
    }

    private final ConcurrentHashMap<Long, Celda> celdas = new ConcurrentHashMap<>();

    /**
     * Tope de chunks registrados. `0` es literal: no se registra nada (el puente siempre pasa un
     * valor positivo). (u_u)
     */
    private final int tope;

    /** Candado de `registrar`: el chequeo de tope y el alta deben ser atomicos juntos. (-_-) */
    private final Object candadoRegistro = new Object();

    public PastorEstado(int topeMaximo) {
        this.tope = Math.max(0, topeMaximo);
    }

    /**
     * Alta de un chunk. NO re-registra: si la clave ya existe se devuelve false y su status manda
     * (el estado nunca se rebobina por una admision tardia). (o_O)
     */
    public boolean registrar(long clave, int status) {
        synchronized (candadoRegistro) {
            if (celdas.size() >= tope) {
                return false;
            }
            return celdas.putIfAbsent(clave, new Celda(status)) == null;
        }
    }

    public boolean eliminar(long clave) {
        return celdas.remove(clave) != null;
    }

    public boolean contiene(long clave) {
        return celdas.containsKey(clave);
    }

    /** Status completado, o -1 si la clave no esta registrada. (o_o) */
    public int status(long clave) {
        Celda c = celdas.get(clave);
        return c == null ? -1 : c.status;
    }

    /** Status en vuelo, o -1 si nadie conduce ese chunk (o no esta registrado). (o_o) */
    public int enVuelo(long clave) {
        Celda c = celdas.get(clave);
        return c == null ? -1 : c.enVuelo.get();
    }

    /**
     * CAS logico del vuelo: -1 -> objetivo. Exactamente UN hilo gana por clave; el resto recibe
     * false y suelta (ley W2: la mutacion es del ganador). Clave ausente = false. (^_^)
     */
    public boolean reclamar(long clave, int objetivo) {
        Celda c = celdas.get(clave);
        if (c == null) {
            return false;
        }
        return c.enVuelo.compareAndSet(-1, objetivo);
    }

    /**
     * Cierre bueno del vuelo: status = max(status, objetivo) y enVuelo = -1. Idempotente y nunca
     * retrocede (un completado tardio de un objetivo viejo no rebaja el status). Si la clave ya no
     * existe no resucita la celda (parar/limpiar manda). (mu_mu)
     */
    public void completado(long clave, int objetivo) {
        Celda c = celdas.get(clave);
        if (c == null) {
            return;
        }
        synchronized (c) {
            if (c.status < objetivo) {
                c.status = objetivo;
            }
            // status ANTES de soltar el vuelo: el siguiente ganador del CAS ya lo ve. (o_O)
            c.enVuelo.set(-1);
        }
    }

    /**
     * Cierre malo del vuelo: enVuelo = -1 y status INTACTO (el chunk se queda donde estaba, el
     * siguiente empujon decide). El unico dueno del vuelo es quien reclamo, asi que `objetivo`
     * solo documenta que vuelo cayo: no se usa como guardia (contrato 2.2 al pie de la letra).
     * (T_T)
     */
    public void caido(long clave, int objetivo) {
        Celda c = celdas.get(clave);
        if (c == null) {
            return;
        }
        c.enVuelo.set(-1);
    }

    public int tamano() {
        return celdas.size();
    }

    /**
     * Snapshot de claves en ORDEN ASCENDENTE. ConcurrentHashMap itera en orden de hash (azar
     * estable): ordenar aqui es lo que hace determinista la eleccion del motor. El array es copia,
     * mutarlo no toca el estado. (^_^)
     */
    public long[] claves() {
        long[] buf = new long[Math.max(4, celdas.size())];
        int n = 0;
        for (Long k : celdas.keySet()) {
            if (n == buf.length) {
                buf = Arrays.copyOf(buf, buf.length * 2);
            }
            buf[n++] = k;
        }
        buf = Arrays.copyOf(buf, n);
        Arrays.sort(buf);
        return buf;
    }

    /** Snapshot ASCENDENTE de las claves con vuelo vivo (enVuelo != -1). (^_^) */
    public long[] clavesEnVuelo() {
        long[] buf = new long[Math.max(4, celdas.size())];
        int n = 0;
        for (java.util.Map.Entry<Long, Celda> e : celdas.entrySet()) {
            if (e.getValue().enVuelo.get() == -1) {
                continue;
            }
            if (n == buf.length) {
                buf = Arrays.copyOf(buf, buf.length * 2);
            }
            buf[n++] = e.getKey();
        }
        buf = Arrays.copyOf(buf, n);
        Arrays.sort(buf);
        return buf;
    }

    /** Borra todo: el motor debe haber parado antes (si no, los vuelos quedan huerfanos). (o_O) */
    public void limpiar() {
        celdas.clear();
    }
}