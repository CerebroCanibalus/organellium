// [DELTA] (2026-10-27) ADR-0020 / pastoreo-total P1. Contadores del PASTOR: fila de clases
// planas (NUNCA dentro de una clase mixin - landmine 18: un static no-@Unique es fatal al boot).
// Puro Java: ningun import de Minecraft, para que el nucleo se pruebe sin servidor. (o_O)
package team.visceral.organellium.worldgen.pastor;

import java.util.concurrent.atomic.AtomicLong;

public final class PastorContadores {

    private PastorContadores() {
    }

    /** Empujones encolados en el motor (impulsar). (^o^) */
    public static final AtomicLong IMPULSOS = new AtomicLong();
    /** applyStep ejecutados (el paso se pidio de verdad). (o_O) */
    public static final AtomicLong PASOS = new AtomicLong();
    /** Pasos cuyo futuro se completo in-situ (sin quedar pendiente). (^_^) */
    public static final AtomicLong COMPLETADOS = new AtomicLong();
    /** Pasos que quedaron pendientes: thenRun armado, el chunk sigue en vuelo. (mu_mu) */
    public static final AtomicLong EN_VUELO = new AtomicLong();
    /** Holder ausente: se suelta, la admision lo re-registrara. (-_-) */
    public static final AtomicLong SIN_HOLDER = new AtomicLong();
    /** Capa no permitida por el nivel de ticket: se suelta o se escala. (o_o) */
    public static final AtomicLong SIN_PERMISO = new AtomicLong();
    /** applyStep LANZO: explosion contada, holder envenenado, jamas se propaga. (T_T) */
    public static final AtomicLong EXPLOSIONES = new AtomicLong();
    /** Fallo al completar un futuro ya ganado (cicatriz): debe ser 0 o el mundo miente. (u_u) */
    public static final AtomicLong CICATRICES = new AtomicLong();
    /** Exigencias registradas por el puente (tickets de demanda). (o_O) */
    public static final AtomicLong TICKETS_ALTA = new AtomicLong();
    /** Re-empujes de vecinos disparados por una dependencia satisfecha. (^_^) */
    public static final AtomicLong REIMPULSOS = new AtomicLong();
    /**
     * Park por DEPENDENCIA DIRECTA ausente (regla 5-bis): el cuerpo habria lanzado y
     * ChunkMap habria matado el servidor, asi que no se conduce. (x_x)
     */
    public static final AtomicLong SIN_DEPENDENCIA = new AtomicLong();
    /**
     * Tareas de generacion de vanilla CALLADAS (`markForCancellation`) porque el pastor ya
     * conduce ese chunk: la diferencia entre competidor y espectador. (o_O)
     */
    public static final AtomicLong TAREAS_CALLADAS = new AtomicLong();

    /**
     * Resumen en UNA sola linea, con TODAS las claves (el ledger y el DONE del driver lo leen
     * sin grep de mas). Las claves van en el orden del contrato 2.1. (o_O)
     */
    public static String resumen() {
        return "impulsos=" + IMPULSOS.get()
                + " pasos=" + PASOS.get()
                + " completados=" + COMPLETADOS.get()
                + " enVuelo=" + EN_VUELO.get()
                + " sinHolder=" + SIN_HOLDER.get()
                + " sinPermiso=" + SIN_PERMISO.get()
                + " explosiones=" + EXPLOSIONES.get()
                + " cicatrices=" + CICATRICES.get()
                + " ticketsAlta=" + TICKETS_ALTA.get()
                + " reimpulsos=" + REIMPULSOS.get()
                + " sinDependencia=" + SIN_DEPENDENCIA.get()
                + " tareasCalladas=" + TAREAS_CALLADAS.get();
    }
}