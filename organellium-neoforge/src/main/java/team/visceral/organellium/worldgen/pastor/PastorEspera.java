// [DELTA] (2026-10-27) ADR-0020 PASTOR - registro de ESPERANTES por (chunk, status).
// Por que existe: el re-impulso geometrico es "dispara y olvida" y tiene una ventana de WAKE
// PERDIDO - un chunk comprueba su dependencia, la encuentra ausente, y el vecino completa justo
// ANTES de que el chunk quede parqueado: nadie lo vuelve a empujar y el chunk muere. Medido en
// p4b: 117 chunks en vuelo para siempre (972/1089) con la tarea de vanilla callada.
//
// Este es el patron de Moonrise/FlowSched: quien espera se REGISTRA y el que completa le dispara
// el callback (aqui: un empujon). Registro ANTES de re-comprobar = la ventana se cierra por
// construccion (si el evento ocurrio entre el check y el registro, la re-comprobacion lo ve;
// si ocurre despues, el que completa encuentra al esperante).
//
// Memoria: las entradas se BORRAN al despertar. Un proveedor que nunca complete deja esperantes
// huerfanos hasta `limpiar()` (por sesion; se cuenta en el resumen como esperantesVivos). (o_O)
package team.visceral.organellium.worldgen.pastor;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

public final class PastorEspera {

    /** Clave de espera: "el chunk `proveedor` alcance el status `status`". (mu_mu) */
    public record Clave(long proveedor, int status) {
    }

    private final ConcurrentHashMap<Clave, Set<Long>> esperantes = new ConcurrentHashMap<>();

    /**
     * Registra que `dependiente` espera a (proveedor, status). Idempotente por pareja: dos
     * registros del mismo dependiente no lo despiertan dos veces. (^o^)
     */
    public void esperar(long dependiente, long proveedor, int status) {
        this.esperantes.computeIfAbsent(new Clave(proveedor, status),
                k -> ConcurrentHashMap.newKeySet()).add(dependiente);
    }

    /**
     * El proveedor alcanzo `status`: devuelve los dependientes que esperaban y BORRA la entrada
     * (un solo uso, como el callback de un ItemTicket). (o_-)
     */
    public long[] despertar(long proveedor, int status) {
        Set<Long> set = this.esperantes.remove(new Clave(proveedor, status));
        if (set == null || set.isEmpty()) {
            return new long[0];
        }
        long[] salida = new long[set.size()];
        int i = 0;
        for (Long k : set) {
            salida[i++] = k;
        }
        return salida;
    }

    /**
     * Muestra legible de los primeros `max` esperantes: "(x,z)@status=n". Es el instrumento que
     * NOMBRA al bloqueador de un atasco (regla 17: el instrumento antes de la cura). (o_O)
     */
    public String muestra(int max) {
        StringBuilder sb = new StringBuilder();
        int puestas = 0;
        for (java.util.Map.Entry<Clave, Set<Long>> en : this.esperantes.entrySet()) {
            if (puestas++ >= max) {
                break;
            }
            Clave k = en.getKey();
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append('(').append(net.minecraft.world.level.ChunkPos.getX(k.proveedor()))
                    .append(',').append(net.minecraft.world.level.ChunkPos.getZ(k.proveedor()))
                    .append(")@").append(k.status()).append('=').append(en.getValue().size());
        }
        return sb.toString();
    }

    /** Esperantes vivos (0 al cerrar una sesion sin huerfanos). (o_O) */
    public int tamano() {
        int total = 0;
        for (Set<Long> set : this.esperantes.values()) {
            total += set.size();
        }
        return total;
    }

    public void limpiar() {
        this.esperantes.clear();
    }
}