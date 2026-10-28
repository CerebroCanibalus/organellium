// [DELTA] (2026-10-27) ADR-0020 / pastoreo-total P1. Demanda del PASTOR con refcount por clave:
// N exigencias vivas -> una sola entrada y el objetivo mas alto pedido. `soltar` elimina la clave
// cuando la ultima exigencia cae (0 fugas de tickets = puerta de P1). Puro Java, sin Minecraft.
// (o_O)
package team.visceral.organellium.worldgen.pastor;

import java.util.Arrays;
import java.util.concurrent.ConcurrentHashMap;

public final class PastorTickets {

    /**
     * Demanda inmutable: el refcount y el objetivo vigente. Inmutable a proposito: dos hilos que
     * lean la misma entrada nunca ven una pareja a medias. (mu_mu)
     */
    private record Demanda(int cuenta, int objetivo) {
    }

    private final ConcurrentHashMap<Long, Demanda> exigidos = new ConcurrentHashMap<>();

    /**
     * Suma una exigencia: refcount++ y objetivo = max(viejo, nuevo). Atomico por clave (compute
     * bloquea el bin), asi que dos hilos pueden exigir el mismo chunk sin perder la cuenta. (^o^)
     */
    public void exigir(long clave, int objetivo) {
        exigidos.compute(clave, (k, v) -> v == null
                ? new Demanda(1, objetivo)
                : new Demanda(v.cuenta() + 1, Math.max(v.objetivo(), objetivo)));
    }

    /**
     * Suelta una exigencia. Devuelve true SOLO si esa era la ultima y la clave desaparecio (es el
     * indicador de "ticket liberado" que el puente audita). Clave inexistente = false. (o_O)
     */
    public boolean soltar(long clave) {
        boolean[] eliminado = {false};
        exigidos.compute(clave, (k, v) -> {
            if (v == null) {
                return null;
            }
            if (v.cuenta() <= 1) {
                eliminado[0] = true;
                return null;
            }
            return new Demanda(v.cuenta() - 1, v.objetivo());
        });
        return eliminado[0];
    }

    /** Objetivo vigente (jamas baja mientras la entrada viva), o -1 si no esta exigido. (o_o) */
    public int objetivo(long clave) {
        Demanda d = exigidos.get(clave);
        return d == null ? -1 : d.objetivo();
    }

    /** Snapshot ASCENDENTE de claves exigidas (copia: mutar el array no toca el estado). (^_^) */
    public long[] vivos() {
        long[] buf = new long[Math.max(4, exigidos.size())];
        int n = 0;
        for (Long k : exigidos.keySet()) {
            if (n == buf.length) {
                buf = Arrays.copyOf(buf, buf.length * 2);
            }
            buf[n++] = k;
        }
        buf = Arrays.copyOf(buf, n);
        Arrays.sort(buf);
        return buf;
    }

    public int tamano() {
        return exigidos.size();
    }

    public void limpiar() {
        exigidos.clear();
    }
}