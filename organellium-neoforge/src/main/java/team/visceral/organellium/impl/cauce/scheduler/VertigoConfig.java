package team.visceral.organellium.impl.cauce.scheduler;

/**
 * W1 VERTIGO fase 1 — configuración.
 *
 * <p>Sigue el patrón de {@code CauceConfig}/{@code EngineConfig}: system
 * properties con override en caliente. VERTIGO reordena las colas de rebuild
 * de secciones por proximidad vertical a la cámara — pure ordering, el estado
 * final es idéntico (regla: orden, NO formato).</p>
 *
 * <p>VERTIGO es una política del scheduler Cauce (fase 1 client-side); vive
 * aquí junto al mecanismo de prioridad que gobierna. La fase 2 (server-side,
 * W3) vivirá en engine/scheduler.</p>
 *
 * <ul>
 *   <li>{@code -Dorganellium.vertigo=false} — desactiva el reordenado.
 *       Default TRUE: reordenar no cambia el resultado, solo el orden.</li>
 *   <li>{@code -Dorganellium.vertigo.yWeight=4.0} — peso vertical del
 *       comparador. score = dx² + W·dy² + dz². Con W=4, una sección a 8
 *       bloques de Y cuesta como una a 16 XZ. Default 4.0.</li>
 *   <li>{@code -Dorganellium.vertigo.minQueue=8} — solo ordenar colas con más
 *       de N elementos (floods). Costo cero en updates pequeños. Default 8.</li>
 * </ul>
 */
// [DELTA] — plan v3 W1: VERTIGO fase 1 (prioridad vertical, política de Cauce).
public final class VertigoConfig {

    private static final boolean PROPERTY_ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.vertigo", "true"));
    private static final float Y_WEIGHT =
            Float.parseFloat(System.getProperty("organellium.vertigo.yWeight", "4.0"));
    private static final int MIN_QUEUE =
            Integer.getInteger("organellium.vertigo.minQueue", 8);

    private static volatile boolean runtimeDisabled = false;

    private VertigoConfig() {
    }

    public static boolean enabled() {
        return PROPERTY_ENABLED && !runtimeDisabled;
    }

    public static float yWeight() {
        return Y_WEIGHT;
    }

    public static int minQueueSize() {
        return MIN_QUEUE;
    }

    /** Runtime toggle for /organellium cauce vertigo on|off. */
    public static void setRuntimeDisabled(boolean disabled) {
        VertigoConfig.runtimeDisabled = disabled;
    }

    public static boolean isRuntimeDisabled() {
        return runtimeDisabled;
    }

    /** Human-readable status (for /organellium cauce vertigo status). */
    public static String report() {
        return "enabled=" + enabled()
                + " | yWeight=" + Y_WEIGHT
                + " | minQueue=" + MIN_QUEUE
                + " | runtimeDisabled=" + runtimeDisabled;
    }
}
