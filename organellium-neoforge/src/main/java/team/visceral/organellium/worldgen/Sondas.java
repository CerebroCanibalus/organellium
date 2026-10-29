// [DELTA] (2026-10-29) - Module: neoforge
//
// EL INTERRUPTOR DE LAS SONDAS DE DESARROLLO DEL WORLDGEN.
//
// POR QUE EXISTE: las sondas del coral y de los arboles se escribieron como
// `if (SONDA_X.incrementAndGet() <= N) { log }` sin guardar. Eso deja un **AtomicInteger
// .incrementAndGet() en la ruta de generacion para siempre**, aunque el jugador no sea
// desarrollador: SONDA_BIOMA corre por cada fallo de cache de bioma (miles por celda) y
// SONDA_CUADRO/SONDA_MEDULA/SONDA_TABLAS por celda. Es coste permanente por un dato que solo se
// usa en desarrollo. (x_x)
//
// COMO SE ARREGLA SIN TOCAR LA LOGICA: se anade un `&& Sondas.ON` DELANTE del incremento. Como
// `ON` es `static final` y solo se escribe en la inicializacion de la clase, C2 lo pliega y
// **elimina la rama y la llamada entera** en el codigo compilado. Con la bandera apagada el coste
// es CERO, no "un atomico barato". (~_~)
//
// QUE SE PIERDE: las lineas `[W-GPU ...]` de diagnostico dejan de salir en una partida normal.
// Es lo que se quiere: son material de desarrollo, no telemetria del jugador.
//
// COMO SE ENCIENDEN: `-Dorganellium.sondas=true`. Tambien se encienden con
// `-Dorganellium.gpu.profiling=true` (compatibilidad: quien perfilaba esperaba verlas, y perfilar
// ya cuesta -13,5 % de tasa, asi que no anade un coste nuevo).
package team.visceral.organellium.worldgen;

/**
 * Gate unico de las sondas de desarrollo del worldgen. Ver la cabecera del fichero.
 *
 * <p>No confundir con las sondas que SI miden un gate de campana (por ejemplo
 * {@code FronteraSonda}): esas tienen su bandera propia, se guardan en el punto de llamada y su
 * numero es el que decide si una pieza entra o no. Este gate es para los volcados de diagnostico
 * que solo sirven mientras se depura.</p>
 */
public final class Sondas {

    /**
     * Apagado por defecto. Si esto cambia de valor en caliente, el JIT deja de plegarlo: es
     * {@code static final} a proposito y NO debe hacerse configurable en runtime. (o_-)
     */
    public static final boolean ON = Boolean.getBoolean("organellium.sondas")
            || Boolean.getBoolean("organellium.gpu.profiling");

    private Sondas() {
    }
}
