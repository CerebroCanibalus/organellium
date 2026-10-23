// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * [DELTA] (2026-10-23) LISTA NEGRA DE PLATAFORMA para el camino GPU del CORAL, con mensaje
 * EXPLICITO.
 *
 * <p><b>POR QUE EXISTE</b>: el modulo OpenCL de C2ME publica una matriz de compatibilidad y en ella
 * hay combinaciones <b>no soportadas</b> con el mismo tipo de kernel que nosotros compilamos
 * (arboles de densidad grandes): Intel Gen11/Gen12 con driver oficial, PoCL con backend CPU (que
 * crashea incluso estando en su lista negra) y Apple. Si el coral se enciende ahi, el fallo se
 * manifiesta como {@code CL_OUT_OF_RESOURCES} o directamente como un cuelgue del cliente, y eso es
 * indistinguible de un bug nuestro.
 *
 * <p><b>REGLA DEL PROYECTO</b>: nada se apaga en silencio. Si esta clase bloquea el coral, escribe
 * un {@code ERROR} con el dispositivo, el vendor, la version de OpenCL, la del driver, el motivo
 * concreto y <b>como forzarlo</b>. El usuario tiene que poder saber por que su maquina no usa el
 * camino GPU sin abrir un log de depuracion.
 *
 * <p>La lista es <b>conservadora y solo bloquea lo documentado como roto</b>; un dispositivo
 * desconocido NO se bloquea (no se castiga lo que no se puede identificar).
 */
public final class OrganelliumGpuCompat {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-GPU");

    /** {@code -Dorganellium.gpu.compat.force=true} = ignorar la lista negra (bajo tu riesgo). */
    private static final boolean FORZAR =
            Boolean.parseBoolean(System.getProperty("organellium.gpu.compat.force", "false"));

    /** Motivo del bloqueo, {@code null} = permitido. Se evalua UNA vez. */
    private static volatile String bloqueo;
    private static volatile boolean evaluado;

    private OrganelliumGpuCompat() {
    }

    /**
     * @return {@code true} si el coral puede usar la GPU en esta maquina.
     */
    public static boolean coralPermitido() {
        evaluar();
        return bloqueo == null;
    }

    /**
     * @return el motivo del bloqueo (texto explicito) o {@code null} si esta permitido.
     */
    public static String motivoBloqueo() {
        evaluar();
        return bloqueo;
    }

    /** Una linea con plataforma + veredicto, para el comando in-game y los informes. */
    public static String informe() {
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        evaluar();
        return String.format("coral=%s | device='%s' vendor='%s' opencl='%s' driver='%s'%s",
                bloqueo == null ? "PERMITIDO" : "BLOQUEADO",
                dev.nombreDispositivo(), dev.vendorDispositivo(), dev.versionDispositivo(),
                dev.versionDriver(), bloqueo == null ? "" : " | motivo: " + bloqueo);
    }

    private static synchronized void evaluar() {
        if (evaluado) {
            return;
        }
        evaluado = true;
        OrganelliumGpuDevice dev = OrganelliumGpuDevice.get();
        if (!dev.isAvailable()) {
            // Sin dispositivo no hay nada que bloquear: el coral ya cae por `isAvailable()`.
            return;
        }
        String motivo = regla(dev.nombreDispositivo(), dev.vendorDispositivo());
        if (motivo == null) {
            LOGGER.info("[W-GPU compat] coral PERMITIDO en '{}' ({}, {}, driver {})",
                    dev.nombreDispositivo(), dev.vendorDispositivo(), dev.versionDispositivo(),
                    dev.versionDriver());
            return;
        }
        if (FORZAR) {
            LOGGER.warn("[W-GPU compat] coral BLOQUEADO por lista negra ({}), pero"
                    + " -Dorganellium.gpu.compat.force=true lo FUERZA. Si el cliente se cuelga o"
                    + " aparecen CL_OUT_OF_RESOURCES, la causa esta aqui.", motivo);
            return;
        }
        bloqueo = motivo;
        LOGGER.error("[W-GPU compat] EL CAMINO GPU DEL CORAL ESTA DESACTIVADO EN ESTA MAQUINA."
                + " Motivo: {}. Plataforma: device='{}' vendor='{}' opencl='{}' driver='{}'."
                + " Se sigue por CPU (el mundo es correcto, solo mas lento)."
                + " Para forzarlo de todas formas: -Dorganellium.gpu.compat.force=true",
                motivo, dev.nombreDispositivo(), dev.vendorDispositivo(),
                dev.versionDispositivo(), dev.versionDriver());
    }

    /**
     * Las reglas. Cada una esta atada a una fuente: la matriz del modulo OpenCL de C2ME (2026) o una
     * medicion nuestra. Nada de "por si acaso".
     */
    private static String regla(String device, String vendor) {
        String d = (device == null ? "" : device).toLowerCase(Locale.ROOT);
        String v = (vendor == null ? "" : vendor).toLowerCase(Locale.ROOT);
        String todo = d + " | " + v;

        // PoCL (backend CPU): crashea incluso con pocl en la lista negra del modulo de C2ME.
        if (todo.contains("pocl")) {
            return "PoCL (OpenCL sobre CPU) es inestable con kernels de worldgen: se cuelga incluso"
                    + " con el backend en lista negra";
        }
        // Intel Gen11 / Gen12 / Gen12.5 (Iris Xe, UHD de 11a-14a gen): NO soportado por el modulo
        // OpenCL de C2ME. Gen9/Gen9.5 (UHD 6xx/7xx) SI esta soportado, por eso la regla es explicita
        // por nombre y no "todo Intel".
        if (v.contains("intel") && (d.contains("iris xe") || d.contains("iris(r) xe"))) {
            return "Intel Xe integrada (Gen12/Xe, 11a-14a gen) no soportada para kernels de worldgen"
                    + " por OpenCL (matriz publica del modulo OpenCL de C2ME)";
        }
        if (v.contains("intel") && d.contains("arc")) {
            // OJO (corregido el 2026-10-23): NO se bloquea "todo Arc". La matriz de C2ME separa
            //   - Arc A-series (Alchemist, Gen12.5 / Xe1)  => NO soportado
            //   - Arc B-series (Battlemage, Gen12.7 / Xe2) => SI soportado ("Gen12.7, Xe2, Xe3 and
            //     beyond: Supported")
            // Bloquear B-series seria castigar una GPU que funciona.
            boolean battlemage = java.util.regex.Pattern.compile("arc.*?\\bb\\d{3}\\b")
                    .matcher(d).find();
            if (!battlemage) {
                return "Intel Arc A-series (Alchemist, Gen12.5) no soportada para kernels de worldgen"
                        + " por OpenCL (matriz publica del modulo OpenCL de C2ME). Las B-series"
                        + " (Battlemage) si estan soportadas: si es una B y se bloqueo, es un fallo de"
                        + " esta lista negra";
            }
        }
        if (v.contains("intel") && d.contains("uhd graphics")) {
            // UHD Graphics 6xx/7xx = Gen9/9.5 (soportado); 7[3-9][0-9] = Gen11/12 (no soportado).
            java.util.regex.Matcher m = java.util.regex.Pattern
                    .compile("uhd graphics\\s*(\\d{3})").matcher(d);
            if (m.find()) {
                int gen = Integer.parseInt(m.group(1));
                if (gen >= 730 && gen < 900) {
                    return "Intel Gen11/Gen12 (UHD Graphics " + gen + ") no soportado para kernels"
                            + " de worldgen por OpenCL (matriz publica del modulo OpenCL de C2ME)";
                }
            }
        }
        // Apple: sin soporte (ni OpenCL propio ni rusticl utilizable).
        if (v.contains("apple")) {
            return "Apple no soporta este camino (OpenCL deprecado y rusticl no aplica)";
        }
        return null;
    }
}
