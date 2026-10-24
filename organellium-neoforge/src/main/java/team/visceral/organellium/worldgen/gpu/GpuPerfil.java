// [DELTA] Organellium (2026-10-24) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

/**
 * [DELTA] (2026-10-24) EL REPARTO GPU POR EVENTOS (diagnostico, default OFF).
 *
 * <p>POR QUE (medido el 2026-10-23/24): el censo mide `nanoTime()` alrededor de ENCOLADOS y
 * el coste real aterrizaba en el primer bloqueo (`rinon=26 s` con `componer=0`); los hitos
 * con `clFinish` por etapa lo atribuian pero SERIALIZANDO la cola (7 drenajes por celda, y
 * con ellos el `ms/celda` subia de 129 a 418: la sonda perturbaba). Aqui cada etapa guarda
 * el EVENTO de su enqueue y se hace UN SOLO `clFinish` al final: despues se leen los
 * timestamps del device (`QUEUED/START/END`) y cada etapa dice espera-en-cola + ejecucion
 * real, sin haber serializado nada. Apagado = `evento()` devuelve null y no se toca nada.
 *
 * <p>REGLA DE RELOJES: los timestamps del device tienen su propio cero; NUNCA se restan con
 * `nanoTime()`. Espera = START-QUEUED y ejecucion = END-START (todo reloj del device).
 */
public final class GpuPerfil {

    private GpuPerfil() {
    }

    /** [DELTA] El interruptor: `-Dorganellium.gpu.profiling=true` (default OFF, cero coste). */
    static final boolean ACTIVO =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.profiling", "false"));

    /**
     * [DELTA] Propiedades de la cola con perfil (timestamps por evento). La cola SIN profiling
     * no los emite por construccion: sin este flag el reparto real no existe.
     */
    public static long propiedadesCola() {
        return ACTIVO ? org.lwjgl.opencl.CL10.CL_QUEUE_PROFILING_ENABLE : 0L;
    }

    /** [DELTA] Un hito pendiente de leer (mismo hilo que encolo: el latido). */
    private static final class Hito {
        final String etapa;
        final org.lwjgl.PointerBuffer evento;
        Hito(String etapa, org.lwjgl.PointerBuffer evento) {
            this.etapa = etapa;
            this.evento = evento;
        }
    }

    private static final ThreadLocal<java.util.List<Hito>> HITOS =
            ThreadLocal.withInitial(java.util.ArrayList::new);

    /**
     * [DELTA] Reserva el evento de un enqueue (para el ultimo argumento de
     * `clEnqueueNDRangeKernel`). Con el perfil apagado devuelve null: la llamada queda igual.
     */
    public static org.lwjgl.PointerBuffer evento(String etapa) {
        if (!ACTIVO) {
            return null;
        }
        org.lwjgl.PointerBuffer ev = org.lwjgl.system.MemoryUtil.memCallocPointer(1);
        HITOS.get().add(new Hito(etapa, ev));
        return ev;
    }

    /** [DELTA] Lee un timestamp (ns, reloj del device) de un evento ya completado. */
    private static long leerTiempo(long evento, int parametro) {
        java.nio.ByteBuffer salida =
                org.lwjgl.BufferUtils.createByteBuffer(Long.BYTES);
        int err = org.lwjgl.opencl.CL10.clGetEventProfilingInfo(evento, parametro, salida, null);
        if (err != org.lwjgl.opencl.CL10.CL_SUCCESS) {
            return -1L;
        }
        return salida.getLong(0);
    }

    /**
     * [DELTA] (2026-10-26) Lee {queued,start,end} (ns device) de un evento. Para el dispatch
     * compartido (corre en el hilo del despachador: el ThreadLocal de `volcar` no lo ve).
     * No libera el evento.
     */
    static long[] tiempos(long evento) {
        return new long[]{
                leerTiempo(evento, org.lwjgl.opencl.CL10.CL_PROFILING_COMMAND_QUEUED),
                leerTiempo(evento, org.lwjgl.opencl.CL10.CL_PROFILING_COMMAND_START),
                leerTiempo(evento, org.lwjgl.opencl.CL10.CL_PROFILING_COMMAND_END)};
    }

    /**
     * [DELTA] Drena UNA vez y devuelve el reparto (`etapa=esperaMs+gpuMs ...`). Libera todos
     * los eventos. Vacio (y sin drenar) si el perfil esta apagado o no hay hitos.
     */
    public static String volcar(long queue) {
        if (!ACTIVO) {
            return "";
        }
        java.util.List<Hito> hitos = HITOS.get();
        if (hitos.isEmpty()) {
            return "";
        }
        org.lwjgl.opencl.CL10.clFinish(queue);
        StringBuilder sb = new StringBuilder(256);
        try {
            for (Hito h : hitos) {
                long ev = h.evento.get(0);
                long encolado = leerTiempo(ev,
                        org.lwjgl.opencl.CL10.CL_PROFILING_COMMAND_QUEUED);
                long inicio = leerTiempo(ev,
                        org.lwjgl.opencl.CL10.CL_PROFILING_COMMAND_START);
                long fin = leerTiempo(ev,
                        org.lwjgl.opencl.CL10.CL_PROFILING_COMMAND_END);
                if (sb.length() > 0) {
                    sb.append(' ');
                }
                if (encolado < 0 || inicio < 0 || fin < 0) {
                    sb.append(h.etapa).append("=sin-perfil");
                } else {
                    // [DELTA] (2026-10-26) MICROsegundos: los kernels van en sub-ms y el `ms`
                    // los truncaba a 0 (todo "0+0ms" aunque hubiera trabajo real).
                    sb.append(h.etapa).append('=')
                            .append((inicio - encolado) / 1_000L).append('+')
                            .append((fin - inicio) / 1_000L).append("us");
                }
            }
        } finally {
            for (Hito h : hitos) {
                try {
                    org.lwjgl.opencl.CL10.clReleaseEvent(h.evento.get(0));
                } catch (Throwable t) {
                    // diagnostico: no se rompe la cosecha por liberar un evento
                }
                org.lwjgl.system.MemoryUtil.memFree(h.evento);
            }
            hitos.clear();
        }
        return sb.toString();
    }
}
