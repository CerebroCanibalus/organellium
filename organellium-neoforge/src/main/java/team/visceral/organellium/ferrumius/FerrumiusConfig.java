// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.ferrumius;

/**
 * Configuracion de Ferrumius.
 */
public class FerrumiusConfig {
    public static volatile boolean ENABLED = false;
    public static volatile boolean SIMD_ENABLED = true;
    public static volatile boolean CACHE_ENABLED = true;
    public static volatile int SIMD_BATCH_SIZE = 8;
    public static volatile boolean DEBUG = false;

    public static void init() {
        ENABLED = Boolean.parseBoolean(System.getProperty("ferrumius.enabled", "false"));
        SIMD_ENABLED = Boolean.parseBoolean(System.getProperty("ferrumius.simd", "true"));
        CACHE_ENABLED = Boolean.parseBoolean(System.getProperty("ferrumius.cache", "true"));
        SIMD_BATCH_SIZE = Integer.parseInt(System.getProperty("ferrumius.simd.batch", "8"));
        DEBUG = Boolean.parseBoolean(System.getProperty("ferrumius.debug", "false"));
    }
}
