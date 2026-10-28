// [DELTA] (2026-10-27) ADR-0019 W1: el MANIFIESTO - la cola del frente demandado, con la
// visibilidad (+10 s) que vanilla/C2ME/Chunky NO tienen. Un solo dueño: el PASEADOR consume;
// el driver (y en W3 el tracker del jugador) ofrece. Dedupe por chunk (una entrada por pos -
// el objetivo es siempre el mismo status-configurado; re-ofrecer una existente es no-op).
// Tope duro con drop del MAS NUEVO (⊘ el flood de admision desborda el presupuesto; lo que se
// cae del manifiesto lo sirve vanilla por la via larga: ⊘ pérdida de correccion, solo de
// adelanto). Rotacion al FINAL en el re-entrego (patron Corazon.pendientes 26-10: ⊘ inanicion).
package team.visceral.organellium.worldgen.paseo;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;

public final class OrganelliumManifiesto {

    /** Entrada: clave del chunk (ChunkPos.asLong) + indice del status objetivo. */
    public static final class Entrada {
        public final long clave;
        public byte objetivo;
        /** [DELTA] W2: true = entrada de PROMO (completar futuros del cuadro, ⊘ conducir
         *  pasos). El bit se hereda en la re-oferta y se FUSIONA por OR en el dedupe: una
         *  entrada core tocada luego por publicar gana el bit promo (⊘ perder la promo por
         *  orden de llegada). */
        public boolean promo;

        Entrada(long clave, int objetivo) {
            this.clave = clave;
            this.objetivo = (byte) objetivo;
        }
    }

    private static final int MAX_ENTRADAS =
            Math.max(256, Integer.getInteger("organellium.paseo.max", 8192));

    private final ArrayDeque<Entrada> cola = new ArrayDeque<>();
    private final Map<Long, Entrada> vivas = new HashMap<>();

    public synchronized void ofrecer(long clave, int objetivo) {
        this.ofrecer(clave, objetivo, false);
    }

    /**
     * [DELTA] W2: oferta del REINTENTO diferido (promoverVencidos): mismo contrato que
     * `ofrecer` pero ⊘ tocar OFRECIDAS (el ledger de promo se lee en sus propios contadores;
     * las re-vividas no son trabajo nuevo ofrecido). Devuelve false solo si la cola esta llena.
     */
    public synchronized boolean ofrecerSilencioso(long clave, int objetivo, boolean promo) {
        Entrada existente = vivas.get(clave);
        if (existente != null) {
            existente.promo |= promo;
            if (objetivo > existente.objetivo) {
                existente.objetivo = (byte) objetivo;
            }
            return true;
        }
        if (cola.size() >= MAX_ENTRADAS) {
            return false;
        }
        Entrada e = new Entrada(clave, objetivo);
        e.promo = promo;
        vivas.put(clave, e);
        cola.addLast(e);
        return true;
    }

    /** [DELTA] W2: oferta con bit promo (la cola del frente NO distingue: el paseador ramifica). */
    public synchronized void ofrecer(long clave, int objetivo, boolean promo) {
        Entrada existente = vivas.get(clave);
        if (existente != null) {
            // Mejora de objetivo sin duplicar: el anillo lo ofrecio barato (SS) y la
            // admision lo sube (SURFACE) - ⊘ perder la subida por dedupe bruto.
            if (objetivo > existente.objetivo) {
                existente.objetivo = (byte) objetivo;
            }
            existente.promo |= promo; // fusión OR (vease arriba)
            return;
        }
        if (cola.size() >= MAX_ENTRADAS) {
            return; // ⊘ flood: se cae el ADELANTO, nunca el chunk (vanilla lo sirve igual)
        }
        Entrada e = new Entrada(clave, objetivo);
        e.promo = promo;
        vivas.put(clave, e);
        cola.addLast(e);
        PaseoContadores.OFRECIDAS.incrementAndGet();
        int n = cola.size();
        if (n > PaseoContadores.COLA_MAX.get()) {
            PaseoContadores.COLA_MAX.set(n);
        }
    }

    /** Saca la siguiente entrada (o null). La entrada sale de `vivas` al ser entregada. */
    public synchronized Entrada tomar() {
        Entrada e = cola.pollFirst();
        if (e != null) {
            vivas.remove(e.clave);
        }
        return e;
    }

    /** Re-entrega al FINAL (rotacion) tras un paso incompleto/en-curso. */
    public synchronized void reofrecir(Entrada e) {
        if (vivas.containsKey(e.clave) || cola.size() >= MAX_ENTRADAS) {
            return;
        }
        vivas.put(e.clave, e);
        cola.addLast(e);
    }

    public synchronized void limpiar() {
        cola.clear();
        vivas.clear();
    }

    public synchronized int tamano() {
        return cola.size();
    }
}
