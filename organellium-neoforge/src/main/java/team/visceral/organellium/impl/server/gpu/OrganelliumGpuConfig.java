// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.gpu;

/**
 * [DELTA] W-GPU (G1): configuración del acelerador OpenCL para worldgen.
 *
 * <p>Kill switch via system property {@code -Dorganellium.gpu=auto|on|off}:
 * <ul>
 *   <li>{@code auto} (default): usa GPU si hay dispositivo OpenCL con fp64; si no,
 *       cae al Tier 2 (CPU FastNoise) sin penalización.</li>
 *   <li>{@code on}: fuerza GPU; si falla la inicialización, loggea y cae a Tier 2.</li>
 *   <li>{@code off}: deshabilita completamente el path GPU (Tier 2 directo).</li>
 * </ul>
 *
 * <p>Filosofía vendor-agnóstica: nadie queda peor que hoy. Sin GPU compatible
 * el usuario obtiene exactamente el comportamiento W3.10 actual.
 */
public final class OrganelliumGpuConfig {

    public enum Mode { AUTO, ON, OFF }

    private static final Mode MODE = parseMode(System.getProperty("organellium.gpu", "auto"));

    /**
     * G3c-wire: llenado de esquinas del interpolador via GPU.
     * Default OFF (experimental) hasta validar paridad con compare-parity FULL.
     * Activar con -Dorganellium.gpu.fill=true.
     */
    private static final boolean FILL =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.fill", "false"));

    private OrganelliumGpuConfig() {
    }

    private static Mode parseMode(String value) {
        if (value == null) return Mode.AUTO;
        return switch (value.trim().toLowerCase()) {
            case "on", "true", "1" -> Mode.ON;
            case "off", "false", "0" -> Mode.OFF;
            default -> Mode.AUTO;
        };
    }

    public static Mode mode() {
        return MODE;
    }

    public static boolean enabled() {
        return MODE != Mode.OFF;
    }

    public static boolean fillEnabled() {
        return enabled() && FILL;
    }
}
