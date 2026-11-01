// [DELTA] (2026-10-31) - Module: neoforge
//
// LA CACHE DE CELDAS DEL SERVIDOR: los bytes ya serializados, por si un jugador los pide.
//
// POR QUE EXISTE: la celda la produce el kombinat y la PUBLICA en `Deposito.publicar`. En ese
// momento todavia no se sabe que jugador la quiere. Cuando llegue el pedido hay que poder
// mandar la celda, y para eso hay que tener sus bytes (o el `Cuadro`, que es lo mismo pero en
// RAM y sin comprimir). (o_-)
//
// EL LIMITE: una celda serializada son ~350 KB (MEDIDO). Con 32 celdas son 11 MB: lo que un
// servidor con cuatro jugadores moviendose puede tener en cache sin doler. Cuando se pasa, sale
// la mas VIEJA (LRU): la que hace tiempo que no se pide. (o_O)
//
// POR QUE NO SE SERIALIZA AL VOLCAR: serializar son ~350 KB de trabajo por celda, y en
// single-player NADIE los quiere (el servidor integrado y el cliente comparten JVM: la via
// directa ya lo tiene). Ahi la cache no se toca nunca: cero coste. (⌒‿⌒)
package team.visceral.organellium.worldgen.sync;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Cache LRU de celdas serializadas en el servidor. Ver la cabecera del fichero.
 */
public final class CacheCeldas {

    /** [DELTA] (2026-10-31) Celdas que caben: 32 x ~350 KB = ~11 MB. (o_-) */
    public static final int MAX_CELDAS_POR_DEFECTO = 32;

    private final int maxCeldas;
    private final Map<Long, byte[]> celdas;

    private long bytes;
    private long entradas;

    public CacheCeldas() {
        this(MAX_CELDAS_POR_DEFECTO);
    }

    public CacheCeldas(int maxCeldas) {
        this.maxCeldas = Math.max(1, maxCeldas);
        this.celdas = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Long, byte[]> eldest) {
                if (size() <= CacheCeldas.this.maxCeldas) {
                    return false;
                }
                CacheCeldas.this.bytes -= eldest.getValue().length;
                CacheCeldas.this.entradas--;
                return true;
            }
        };
    }

    /** Mete una celda (serializada). Si ya estaba, se reemplaza. (o_-) */
    public synchronized void poner(long clave, byte[] datos) {
        if (datos == null) {
            return;
        }
        byte[] viejo = this.celdas.put(clave, datos);
        if (viejo != null) {
            this.bytes -= viejo.length;
        } else {
            this.entradas++;
        }
        this.bytes += datos.length;
    }

    /** La celda, o {@code null} si el servidor no la tiene (todavia). (o_-) */
    public synchronized byte[] obtener(long clave) {
        return this.celdas.get(clave);
    }

    /** Si el servidor tiene la celda. (o_-) */
    public synchronized boolean tiene(long clave) {
        return this.celdas.containsKey(clave);
    }

    /** Celdas en la cache. (o_-) */
    public synchronized int celdas() {
        return this.celdas.size();
    }

    /** Bytes en la cache. (o_-) */
    public synchronized long bytes() {
        return this.bytes;
    }

    /** El tope de celdas (para la sonda). (o_-) */
    public int maxCeldas() {
        return this.maxCeldas;
    }
}
