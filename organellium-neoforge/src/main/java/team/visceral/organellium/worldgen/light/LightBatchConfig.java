// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

/**
 * [DELTA] W4.1 ataque 3 - configuracion del corte de batch del light engine.
 *
 * <p>Vanilla acumula tareas de luz en {@code lightTasks} y las procesa en ventanas de
 * <b>1000</b>. Los dos sitios REALES en bytecode (verificado con javap): el trigger
 * {@code if (size >= 1000)} vive en el metodo sintetico {@code lambda$addTask$15}
 * (javac extrae el cuerpo del lambda de addTask) y la ventana en
 * {@code Math.min(size, 1000)} de {@code runUpdate}. Medido en W4.0: batch max =
 * <b>234ms</b> en un hilo serial - cualquier tarea de luz (chunk-completion, ediciones)
 * espera detras de ese lote. Con {@code organellium.light.batchSplit=true} los dos
 * literales se reescriben al tamano configurado (flag
 * {@code organellium.light.batchSize}, default 1000 = vanilla). El tercer literal
 * ({@code taskPerBatch} en el ctor) esta sin usos en todo el extract - no se toca.</p>
 *
 * <p><b>Por que juntos</b>: si solo baja el trigger, la ventana vanilla tomaria
 * {@code min(size,1000)} y todo sigue igual; si solo baja la ventana, el trigger sigue
 * acumulando 1000 y los sobrantes quedan varados hasta el proximo trigger (latencia).
 * Los dos literales cambian siempre al MISMO valor. (El trigger esta en
 * {@code lambda$addTask$15}, no en {@code addTask} - verificado con javap: javac
 * extrae el cuerpo del lambda a un metodo sintetico.)</p>
 *
 * <p><b>Clamp 32..1000</b>: por debajo de 32 el numero de {@code runUpdate} se dispara
 * y CADA uno paga {@code storage.swapSectionMap()} (clon del mapa de secciones = el
 * costo L1) - posible regresion; por encima de 1000 solo se alargaria el tail (al
 * reves del objetivo). Rango exacto se elige con A/B en la sonda (batch max/p99).</p>
 *
 * <p><b>Paridad</b>: el corte NO cambia ni el orden de las tareas ni el resultado de
 * la luz - mismas tareas, mismo orden, ventanas mas chicas; el BFS drena las colas
 * completo en cada llamada (punto fijo confluente). Lo que cambia es la INTERCALACION
 * BFS/tareas, nunca el estado final. Gate de validacion: gametests + smoke A/B.</p>
 */
public final class LightBatchConfig {

    /** Gate de aplicacion del mixin (booleano, patron MixinPlugin.FLAG_GATED_MIXINS). */
    public static final String FLAG = "organellium.light.batchSplit";
    /** Tamano del batch cuando el gate esta ON (int; default 1000 = vanilla). */
    public static final String SIZE_FLAG = "organellium.light.batchSize";

    /** Literal vanilla (trigger y ventana). */
    public static final int VANILLA = 1000;
    public static final int MIN = 32;

    private LightBatchConfig() {
    }

    public static boolean isEnabled() {
        return Boolean.getBoolean(FLAG);
    }

    /** Tamano efectivo del batch (lee el flag y aplica el clamp). */
    public static int current() {
        int v = Integer.getInteger(SIZE_FLAG, VANILLA);
        if (v < MIN) {
            return MIN;
        }
        return Math.min(v, VANILLA);
    }
}
