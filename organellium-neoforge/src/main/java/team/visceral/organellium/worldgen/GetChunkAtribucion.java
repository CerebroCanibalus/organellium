// [DELTA] (2026-10-30) - Module: neoforge
//
// ATRIBUCION DE LLAMADAS A `ServerChunkCache.getChunk`. Material de desarrollo.
//
// EL PROBLEMA QUE MIDE: una corrida de pregen de 289 chunks reporto 14.110.720 llamadas a
// `ServerChunkCache.getChunk` (11,5 M en los ultimos 10 s = ~25.600 por tick) con solo 3 lentas.
// Eso no es un atasco: es un BUCLE APRETADO llamando a la API, y el contador total no dice quien.
//
// POR QUE UN CONTADOR POR SITIO Y NO UN JFR: a 1,15 M llamadas/s cacheadas, cada llamada dura
// nanosegundos y no sale en un muestreo por tiempo. Lo que hay que medir no es cuanto cuesta una
// llamada, es CUANTAS hace cada sitio, y eso se acumula sin muestrear tiempo.
//
// COSTE CON LA BANDERA APAGADA: una lectura de `static final boolean` por llamada. Nada mas: el
// `getStackTrace` vive detras del `if (ON)` y solo se ejecuta 1 de cada 4096 llamadas.
//
// REGLA DE LA CASA (L5): la sonda NO puede cambiar el comportamiento. Solo lee el stack y suma
// contadores; no toca el chunk, no bloquea y no cambia el orden de nada. (o_-)
package team.visceral.organellium.worldgen;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * [DELTA] (2026-10-30) Quien llama a {@code getChunk}: tabla de sitios de llamada.
 *
 * <p>Apagada por defecto. Encender con {@code -Dorganellium.probe.getchunk=true}.</p>
 */
public final class GetChunkAtribucion {

    /** Bandera propia (L5). Apagada por defecto. */
    public static final boolean ON = Boolean.getBoolean("organellium.probe.getchunk");

    /** Una de cada cuantas llamadas se mira el stack. 4096 da ~280 muestras/s a 1,15 M/s. */
    private static final long CADA = Long.getLong("organellium.probe.getchunk.cada", 4096L);

    /** Top de sitios que se publican. */
    private static final int TOP = 12;

    private static final LongAdder LLAMADAS = new LongAdder();
    private static final Map<String, LongAdder> SITIOS = new ConcurrentHashMap<>();

    private GetChunkAtribucion() {
    }

    /**
     * Registra una llamada. Se llama en el HEAD de {@code ServerChunkCache.getChunk}.
     *
     * <p>El stack se mira solo 1 de cada {@link #CADA}: con 1,15 M/s serian 280 muestras por
     * segundo, suficiente para ordenar culpables y barato de verdad. (o_-)</p>
     */
    public static void registrar() {
        LLAMADAS.increment();

        long n = LLAMADAS.sum();

        if (n % CADA != 0L) {
            return;
        }

        String sitio = primerSitioExterno();

        if (sitio != null) {
            SITIOS.computeIfAbsent(sitio, k -> new LongAdder()).increment();
        }
    }

    /**
     * El primer frame que NO es el mixin, ni `ServerChunkCache`, ni el propio JDK.
     *
     * <p>Se devuelve {@code clase.metodo:linea} porque el mismo metodo desde dos lineas distintas
     * es dos culpables distintos: un bucle mal puesto y una llamada suelta se distinguen por ahi.
     * (x_x)</p>
     */
    private static String primerSitioExterno() {
        try {
            StackTraceElement[] pila = Thread.currentThread().getStackTrace();

            for (StackTraceElement f : pila) {
                String clase = f.getClassName();

                if (clase.startsWith("java.")
                        || clase.startsWith("jdk.")
                        || clase.startsWith("sun.")
                        || clase.equals("team.visceral.organellium.worldgen.GetChunkAtribucion")
                        || clase.startsWith("team.visceral.organellium.worldgen.mixin.server.MixinServerChunkCacheWait")
                        || clase.equals("net.minecraft.server.level.ServerChunkCache")
                        // [DELTA] (2026-10-30) `Level.getChunk` es un frame INTERMEDIO: la primera
                        // corrida se paro ahi y todas las muestras cayeron en el mismo sitio falso.
                        // Hay que atravesarlo para llegar a quien lo pide de verdad. (x_x)
                        || clase.equals("net.minecraft.world.level.Level")
                        || clase.equals("net.minecraft.world.level.LevelReader")) {
                    continue;
                }

                // El hilo es la mitad del diagnostico: el cliente y el servidor comparten este
                // contador, y "14 M de llamadas" no significa lo mismo en uno que en otro. (o_-)
                return Thread.currentThread().getName() + " | " + clase + "." + f.getMethodName() + ":" + f.getLineNumber();
            }
        } catch (Throwable t) {
            return "error:" + t.getClass().getSimpleName();
        }

        return null;
    }

    /** Tabla ordenada para el log. Vacia si la bandera esta apagada. */
    public static String report() {
        if (!ON) {
            return "";
        }

        long total = LLAMADAS.sum();

        if (total == 0L) {
            return "[getchunk] sin llamadas";
        }

        StringBuilder sb = new StringBuilder();
        sb.append("[getchunk] llamadas=").append(total)
                .append(" muestras=").append(CADA).append(" cada una, sitios=").append(SITIOS.size());

        SITIOS.entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().sum(), a.getValue().sum()))
                .limit(TOP)
                .forEach(e -> {
                    long n = e.getValue().sum();

                    sb.append("\n  ").append(n).append("  ").append(e.getKey());
                });

        return sb.toString();
    }

    /** Solo para el arnes: deja el contador a cero entre brazos. */
    public static void reset() {
        LLAMADAS.reset();
        SITIOS.clear();
    }
}
