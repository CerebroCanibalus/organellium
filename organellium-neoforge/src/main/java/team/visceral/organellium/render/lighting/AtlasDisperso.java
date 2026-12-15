// [DELTA] S0 del plan `atlas-disperso.md`: CONSULTAR e INFORMAR los soportes de residencia
// dispersa del device. No cambia nada: es la puerta de "se puede?" antes de tocar el atlas. (o_-)
//
// [DELTA] S0-bis (2026-12-14): EL SOPORTE SE CONSULTA POR FORMATO, Y SE DECIDE POR APARATO.
// `sparseResidencyImage2D=true` en las features NO garantiza que el FORMATO del atlas
// (R8G8B8A8_UINT, 2D, 1 muestra, sampled|storage, tiling optimal) admita residencia dispersa:
// eso lo dice `vkGetPhysicalDeviceSparseImageFormatProperties`. Y como la respuesta depende
// del driver y del aparato, la decision NO es una lista fija de dispositivos (envejece): se
// consulta en tiempo de ejecucion y `organellium.light.atlas.disperso=auto` enciende solo si
// el aparato lo soporta. `on`/`off` son los brazos manuales. (o_-)
package team.visceral.organellium.render.lighting;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.device.DeviceManager;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VK10;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkExtent3D;
import org.lwjgl.vulkan.VkPhysicalDevice;
import org.lwjgl.vulkan.VkPhysicalDeviceFeatures;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties;
import org.lwjgl.vulkan.VkPhysicalDeviceSparseProperties;
import org.lwjgl.vulkan.VkSparseImageFormatProperties;

import java.nio.IntBuffer;
import java.util.Locale;

public final class AtlasDisperso {

    /**
     * El interruptor del atlas disperso: `auto` (por defecto), `on` u `off`.
     *
     * <ul>
     *   <li>{@code auto}: se enciende si el FORMATO del atlas soporta residencia dispersa Y el
     *       device garantiza CEROS en lecturas no residentes ({@code residencyNonResidentStrict}).</li>
     *   <li>{@code on}: se enciende si el formato lo soporta, aunque no haya ceros garantizados
     *       (brazo de experimento: el consumidor acepta contenido indefinido donde no haya pagina).</li>
     *   <li>{@code off}: nunca. Es el atlas de siempre.</li>
     * </ul>
     *
     * <p>Si el driver tropieza, {@code off} deja el atlas de siempre. (o_-)</p>
     */
    public static final String CLAVE = "organellium.light.atlas.disperso";

    /** El formato de los atlas A/B del campo (`OrganelliumField`): 2D, 1 muestra. */
    public static final int FORMATO = VK10.VK_FORMAT_R8G8B8A8_UINT;
    /** El uso real de A/B: el fragment lo MUESTREA y el compute lo ESCRIBE. */
    public static final int USO = VK10.VK_IMAGE_USAGE_SAMPLED_BIT | VK10.VK_IMAGE_USAGE_STORAGE_BIT;

    /**
     * Sonda de S1 (default OFF): crea una imagen dispersa del tamano del atlas, la ata ENTERA a la
     * pagina cero, la publica en el log y la destruye. Valida en un arranque el mip tail, la
     * granularidad real y que `vkQueueBindSparse` funciona en este driver, sin tocar el render.
     */
    public static final String CLAVE_SONDA = "organellium.light.atlas.sonda";

    /**
     * Lo que el device dice del FORMATO del atlas. {@code soportado} es la puerta de S1; la
     * granularidad es el tamano minimo de pagina (el pool de S1 se reserva con el).
     */
    public record Soporte(boolean soportado, int granularidadX, int granularidadY, int granularidadZ, int flags) {
    }

    /** La decision del aparato: modo pedido, soporte consultado y si se enciende. */
    public record Decision(String modo, Soporte soporte, boolean estricta, boolean activo) {
    }

    /** Se consulta UNA vez por proceso (el soporte no cambia mientras corre). (o_-) */
    private static volatile Decision decision;

    private AtlasDisperso() {
    }

    /**
     * El soporte disperso del FORMATO del atlas en este aparato, cacheado.
     *
     * <p>Sin device (tests, arranque temprano) devuelve una decision OFF sin cachear: no hay
     * respuesta que valga hasta que exista el device. (o_-)</p>
     */
    public static Decision decision() {
        Decision d = decision;
        if (d != null) {
            return d;
        }
        VkPhysicalDevice pd = DeviceManager.physicalDevice;
        if (pd == null) {
            return new Decision(modo(team.visceral.organellium.glue.config.OrganelliumFlags.get(CLAVE)),
                    null, false, false);
        }
        synchronized (AtlasDisperso.class) {
            d = decision;
            if (d == null) {
                Soporte s = consultar(pd);
                boolean estricta = estricta(pd);
                String m = modo(team.visceral.organellium.glue.config.OrganelliumFlags.get(CLAVE));
                d = new Decision(m, s, estricta, decide(m, s.soportado(), estricta));
                decision = d;
            }
            return d;
        }
    }

    /** {@code true} si el atlas disperso se enciende en este aparato (lo lee S1). */
    public static boolean activo() {
        return decision().activo();
    }

    /**
     * Publica en el log lo que el device puede hacer y lo que se decidio.
     *
     * <p>Se llama al arrancar, cuando el device ya existe. Si no hay device (tests), no dice nada
     * y no rompe. (o_-)</p>
     */
    public static void informar() {
        VkPhysicalDevice pd = DeviceManager.physicalDevice;
        if (pd == null) {
            return;
        }
        Decision d = decision();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK11.vkGetPhysicalDeviceProperties(pd, props);
            // Los dos soportes que nos importan son features CORE (no hace falta Features2). (o_-)
            VkPhysicalDeviceFeatures f = VkPhysicalDeviceFeatures.calloc(stack);
            VK11.vkGetPhysicalDeviceFeatures(pd, f);
            VkPhysicalDeviceSparseProperties sp = props.sparseProperties();
            Soporte s = d.soporte();
            String razon;
            if (!s.soportado()) {
                razon = "el formato del atlas no admite residencia dispersa: se queda el atlas de hoy";
            } else if ("auto".equals(d.modo()) && !d.estricta()) {
                razon = "sin ceros garantizados en lecturas no residentes: auto se queda OFF";
            } else {
                razon = "atlas disperso habilitado";
            }
            Initializer.LOGGER.info("[atlas] disperso: sparseBinding={} sparseResidencyImage2D={}"
                            + " estricta={} mipAlineado={} direcciones={} MB | formato=R8G8B8A8_UINT 2D"
                            + " muestras=1 sampled|storage optimal => {} (bloque={}x{}x{} flags=0x{})"
                            + " | modo={} => {} ({})",
                    f.sparseBinding(), f.sparseResidencyImage2D(),
                    sp.residencyNonResidentStrict(), sp.residencyAlignedMipSize(),
                    props.limits().sparseAddressSpaceSize() / (1024.0 * 1024.0),
                    s.soportado() ? "SOPORTADO" : "NO soportado",
                    s.granularidadX(), s.granularidadY(), s.granularidadZ(),
                    Integer.toHexString(s.flags()),
                    d.modo(), d.activo() ? "ON" : "OFF", razon);
        }
        // Sonda de S1: solo si el aparato es apto y se pide por flag. Crea, ata y DESTRUYE.
        // NUNCA puede tumbar el arranque: una excepcion aqui (medido: un OOM de pila en los binds)
        // rompia el setup del mod ENTERO y el juego arrancaba sin Organellium. (x_x)
        if (d.activo() && team.visceral.organellium.glue.config.OrganelliumFlags
                .getBoolean(CLAVE_SONDA, false)) {
            try {
            net.vulkanmod.vulkan.texture.ImagenDispersa sonda =
                    net.vulkanmod.vulkan.texture.ImagenDispersa.crear(
                            OrganelliumField.ATLAS_W, OrganelliumField.ATLAS_H_TOTAL, FORMATO, USO);
                if (sonda != null) {
                    sonda.atarTodoCero();
                    Initializer.LOGGER.info("[atlas] S1 sonda: {}x{} paginas atadas a la pagina cero"
                                    + " (residente={} B); se destruye sin tocar el render",
                            sonda.paginasX(), sonda.paginasY(), sonda.residenteBytes());
                    sonda.cerrar();
                }
            } catch (Throwable t) {
                Initializer.LOGGER.warn("[atlas] S1 sonda fallo (no rompe el arranque): {}", t.toString());
            }
        }
    }

    /**
     * Consulta el soporte disperso del FORMATO del atlas (bloque minimo, flags). (o_-)
     *
     * <p>{@code VkSparseImageFormatProperties} puede traer varias entradas (una por combinacion
     * de flags); se publica la primera y el tamano de la lista va en el log si importa. Para
     * A/B (sin mips) el driver devuelve una.</p>
     */
    static Soporte consultar(VkPhysicalDevice pd) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer count = stack.callocInt(1);
            VK10.vkGetPhysicalDeviceSparseImageFormatProperties(pd, FORMATO, VK10.VK_IMAGE_TYPE_2D,
                    VK10.VK_SAMPLE_COUNT_1_BIT, USO, VK10.VK_IMAGE_TILING_OPTIMAL, count, null);
            int n = count.get(0);
            if (n <= 0) {
                return new Soporte(false, 0, 0, 0, 0);
            }
            count.put(0, n);
            VkSparseImageFormatProperties.Buffer props = VkSparseImageFormatProperties.calloc(n, stack);
            VK10.vkGetPhysicalDeviceSparseImageFormatProperties(pd, FORMATO, VK10.VK_IMAGE_TYPE_2D,
                    VK10.VK_SAMPLE_COUNT_1_BIT, USO, VK10.VK_IMAGE_TILING_OPTIMAL, count, props);
            VkSparseImageFormatProperties p = props.get(0);
            VkExtent3D g = p.imageGranularity();
            return new Soporte(true, g.width(), g.height(), g.depth(), p.flags());
        }
    }

    /** {@code true} si una lectura de pagina no residente devuelve CERO por spec. (o_-) */
    static boolean estricta(VkPhysicalDevice pd) {
        try (MemoryStack stack = MemoryStack.stackPush()) {
            VkPhysicalDeviceProperties props = VkPhysicalDeviceProperties.calloc(stack);
            VK11.vkGetPhysicalDeviceProperties(pd, props);
            return props.sparseProperties().residencyNonResidentStrict();
        }
    }

    /** Normaliza el valor del flag: `auto` (default), `on` u `off`. (o_-) */
    public static String modo(String pedido) {
        if (pedido == null) {
            return "auto";
        }
        return switch (pedido.trim().toLowerCase(Locale.ROOT)) {
            case "on", "true", "1", "si" -> "on";
            case "off", "false", "0", "no" -> "off";
            default -> "auto";
        };
    }

    /**
     * La decision, pura (testeable sin device): modo normalizado + soporte + ceros garantizados.
     *
     * <p>Un formato no soportado manda sobre todo: ni `on` inventa soporte. (o_-)</p>
     */
    public static boolean decide(String modo, boolean soportado, boolean estricta) {
        if (!soportado) {
            return false;
        }
        return switch (modo) {
            case "off" -> false;
            case "on" -> true;
            default -> estricta;
        };
    }
}
