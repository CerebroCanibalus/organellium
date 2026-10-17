// [DELTA] Ferrumius (2026-10-05) - Module: ferrumius
package team.visceral.organellium.ferrumius;

/**
 * Configuracion de Ferrumius.
 */
public class FerrumiusConfig {
    // [DELTA] (2026-10-18) DEFAULT ADOPTADO: el motor de superficie en Rust pasa a ON por defecto
    // (decision del General: "adoptar el stack como default"). Solo gatea el motor de superficie
    // (FerrumiusSurfaceMixin) + una linea de log; NO enciende features de ore ni nada mas.
    // Coste declarado: el determinismo por bloque baja (parity: control 43.5% de mismatch vs
    // 61.2% con el stack) - aceptado como cambio de comportamiento de producto.
    public static volatile boolean ENABLED = true;
    public static volatile boolean SIMD_ENABLED = true;
    public static volatile boolean CACHE_ENABLED = true;
    public static volatile int SIMD_BATCH_SIZE = 8;
    public static volatile boolean DEBUG = false;

    public static void init() {
        ENABLED = Boolean.parseBoolean(System.getProperty("ferrumius.enabled", "true"));
        SIMD_ENABLED = Boolean.parseBoolean(System.getProperty("ferrumius.simd", "true"));
        CACHE_ENABLED = Boolean.parseBoolean(System.getProperty("ferrumius.cache", "true"));
        SIMD_BATCH_SIZE = Integer.parseInt(System.getProperty("ferrumius.simd.batch", "8"));
        DEBUG = Boolean.parseBoolean(System.getProperty("ferrumius.debug", "false"));
    }
}
