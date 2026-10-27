// [DELTA] (2026-10-27) ADR-0019 / paseo-pushgen W1. Contadores del PASEO: una fila de clases
// planas (⊘ en clase mixin - landmine 18). Sumario via LOGGER cada N pasos; el resumen() va
// al DONE del driver para que el ledger lo lea sin grep de más. Ley L13: aqui se apunta TAMBIEN
// la atribucion D|Q que el paseo debe mover (D baja, Q quieta) - la lee PhaseGapStats, nosotros
// solo actividad del drive. (⌒‿⌒)
package team.visceral.organellium.worldgen.paseo;

import java.util.concurrent.atomic.AtomicLong;

public final class PaseoContadores {

    private PaseoContadores() {
    }

    /** Entradas ofrecidas al manifiesto. */
    public static final AtomicLong OFRECIDAS = new AtomicLong();
    /** Pasos (applyStep) ejecutados por el paseador. */
    public static final AtomicLong PASOS = new AtomicLong();
    /** Capas encontradas ya hechas (el walk avanza sin gastar applyStep). */
    public static final AtomicLong YA_HECHAS = new AtomicLong();
    /** applyStep devolvio futuro pendiente: paso en vuelo (⊘ repetir ya). */
    public static final AtomicLong EN_CURSO = new AtomicLong();
    /** Capa no permitida por ticket -> escalada de ticket. */
    public static final AtomicLong SIN_PERMISO = new AtomicLong();
    public static final AtomicLong ESCALADAS = new AtomicLong();
    /** holder inexistente para la entrada (⊘ ticket vivo) - se suelta la entrada. */
    public static final AtomicLong SIN_HOLDER = new AtomicLong();
    /** Carrera contra un task vanilla (ISE de bump) - benigna, re-ofrecida. */
    public static final AtomicLong CARRERAS = new AtomicLong();
    /** Resultado de error en futuro completo (se re-entrega al wake vanilla). */
    public static final AtomicLong ERRORADAS = new AtomicLong();
    /** Entradas soltadas por techo del gradiente (el paseo no puede ni debe forzarlo). */
    public static final AtomicLong TECHOS = new AtomicLong();
    /** Fallos del beat (el hilo es inmortal: los cuenta, loguea y sigue). */
    public static final AtomicLong FALLOS = new AtomicLong();
    /** Entradas cumplidas (persisted >= objetivo). */
    public static final AtomicLong CUMPLIDAS = new AtomicLong();
    /** Max historico de la cola del manifiesto. */
    public static final AtomicLong COLA_MAX = new AtomicLong();

    public static String resumen() {
        return "ofrecidas=" + OFRECIDAS.get() + " pasos=" + PASOS.get()
                + " cumplidas=" + CUMPLIDAS.get() + " yaHechas=" + YA_HECHAS.get()
                + " enCurso=" + EN_CURSO.get() + " sinPermiso=" + SIN_PERMISO.get()
                + " escaladas=" + ESCALADAS.get() + " techos=" + TECHOS.get()
                + " sinHolder=" + SIN_HOLDER.get()
                + " carreras=" + CARRERAS.get() + " erradas=" + ERRORADAS.get()
                + " latidosFallecidos=" + FALLOS.get()
                + " colaMax=" + COLA_MAX.get();
    }
}
