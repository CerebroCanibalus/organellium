// [DELTA] U1 R4 (2026-10-12): MSAA real + VK_EXT_sample_locations. La rama de
// PROMEDIADO de la tecnica "Gaussian Antialiasing" (Bob Burrough): el pipeline
// renderiza N samples por pixel (VK_SAMPLE_COUNT_2/4_BIT) con posiciones de muestra
// CUSTOM (grid 1x1 = count x spp = 2 o 4 posiciones, patron rotated-grid fijo) y el
// render pass los RESUELVE (pResolveAttachments + depth AVERAGE) => promediado POR
// FRAME dentro del propio frame (NO estocastico 1-spp). Un jitter GLOBAL acotado
// (+/-0.10 por eje, modulo 1, clamp al rango del device) por frame cicla el patron
// temporalmente SIN saltos de media pantalla (persistencia de vision encima).
// El device GTX1060 reporta maxGrid=1x1 => el patron DEBE ser grid 1x1 con
// count = spp (VU legal). Un grid 4x4 era el bug que causaba ruido: el driver se
// quedaba con 1 posicion global por frame.
// Spec verificada: coord upper-left origin dentro del pixel (VkSampleLocationEXT),
// rango device [0.0,0.9375]; sampleLocationsInfo del pipeline se ignora con dynamic
// state (VkPipelineSampleLocationsStateCreateInfoEXT) -> patron libre por frame.
// Fallback: si el device no reporta VK_SAMPLE_COUNT_1_BIT en sampleLocationSampleCounts
// o la extension falta -> enabled()=false con log one-shot = muestreo vanilla.
package net.vulkanmod.render.aa;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.EXTSampleLocations;
import org.lwjgl.vulkan.VK11;
import org.lwjgl.vulkan.VkPhysicalDeviceProperties2;
import org.lwjgl.vulkan.VkPhysicalDeviceSampleLocationsPropertiesEXT;
import org.lwjgl.vulkan.VkSampleLocationEXT;
import org.lwjgl.vulkan.VkSampleLocationsInfoEXT;

import java.util.concurrent.ThreadLocalRandom;

public final class GaussianAASampleLocations {

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");

    /** Techo del flag organellium.render.aaSamples (acepta 2 o 4; otro => 4). */
    public static final int MAX_SAMPLES = 4;

    /** Tope seguro de coordenada del patron (rango maximo medido en el device). */
    public static final float COORD_SAFE_MAX = 0.9375f;

    /** Amplitud del jitter temporal global por eje (modulo 1, luego clamp). */
    public static final float JITTER_AMPLITUDE = 0.10f;

    // Patron base fijo por spp (posiciones sub-pixel, origin upper-left, dentro de
    // [0, COORD_SAFE_MAX]). spp=4: rotated-grid del diseno; spp=2: diagonal.
    // [DELTA] Fix typo del patron: rotated-grid canonico 4x (1,3),(3,7),(5,1),(7,5)/8
    // (cada coordenada usada exactamente 2 veces = sin bias direccional; el spec previo
    // duplicaba X=0.875).
    //
    // [DELTA PlaneEdgeAA 2026-10-14] La MUESTRA 0 va en el CENTRO del pixel (0.5, 0.5).
    // MOTIVO (diagnostico pedido por el General): el resolve lee `texelFetch(MsaaColor,
    // px, 0)` para los pixeles SIN AA, y el shader corre POR PIXEL (no por muestra) => las
    // muestras de un pixel tienen el mismo color SALVO cuando el pixel cruza dos triangulos
    // (exactamente las costuras entre bloques). Ahi la muestra 0 puede caer en el bloque
    // VECINO mientras el centro pertenece a este => el resolve escribia el color del bloque
    // equivocado = una linea sutil en cada borde, que EMPEORA CON LA DISTANCIA (la sangria
    // del atlas en los mips) y aparece en TODO lo texturizado (bloques, cross-quads y hasta
    // las nubes, que no escriben el buffer de plano => prueba de que NO era el clasificador).
    // Con el patron ESTANDAR del driver (2x = (0.75,0.75)/(0.25,0.25)) NINGUNA muestra cae
    // en el centro => el readout desplazaba la imagen +0.25px en x e y.
    private static final float[] BASE4_X = {0.5f, 0.125f, 0.875f, 0.375f};
    private static final float[] BASE4_Y = {0.5f, 0.375f, 0.625f, 0.875f};
    private static final float[] BASE2_X = {0.5f, 0.25f};
    private static final float[] BASE2_Y = {0.5f, 0.75f};

    // [DELTA 2026-10-15] spp=8 (Muy alto): rotated grid 8-rook canonico (cada coordenada
    // usada UNA vez por eje => sin bias direccional), con la MUESTRA 0 movida al CENTRO
    // (0.5,0.5) por el MISMO motivo que 4x: el resolve lee texelFetch(MsaaColor, px, 0) para
    // los pixeles sin AA y el shader corre POR PIXEL, asi que la muestra 0 debe caer en el
    // centro exacto o el readout se desplaza y vuelve la linea en cada costura.
    // Todas las coordenadas dentro de [0, COORD_SAFE_MAX=0.9375].
    private static final float[] BASE8_X = {0.5f, 0.0625f, 0.5625f, 0.1875f, 0.8125f, 0.3125f, 0.6875f, 0.9375f};
    private static final float[] BASE8_Y = {0.5f, 0.4375f, 0.3125f, 0.6875f, 0.0625f, 0.8125f, 0.5625f, 0.9375f};

    private static volatile boolean extensionPresent;
    private static volatile boolean supported;
    private static volatile boolean probeRan;
    private static volatile float jitterX;
    private static volatile float jitterY;
    private static volatile float coordMin = 0.0f;
    private static volatile float coordMax = COORD_SAFE_MAX;

    private GaussianAASampleLocations() {
    }

    /**
     * Probe en runtime (se llama al crear el device, antes de cualquier pipeline):
     * extension presente + sampleLocationSampleCounts contiene VK_SAMPLE_COUNT_1_BIT
     * (MC usa pipelines de1 sample - es LA pregunta de la GTX 1060).
     * NOTA: VK_EXT_sample_locations NO tiene feature struct en Vulkan (verificado en
     * la spec: los See-Also de VkSampleLocationsInfoEXT/VkPipelineSampleLocationsState
     * no listan ningun FeaturesEXT y LWJGL no lo expone) -> habilitar la extension de
     * device es suficiente. One-shot SIEMPRE (flag nunca-llegado vs no-soportado).
     */
    public static void probe(org.lwjgl.vulkan.VkPhysicalDevice physicalDevice) {
        if (probeRan) {
            return;
        }
        probeRan = true;

        boolean active = GaussianAA.active();
        try (MemoryStack stack = MemoryStack.stackPush()) {
            // 1) Extension de device presente? (enumeracion en2 llamadas: count -> buffer)
            java.nio.IntBuffer pCount = stack.ints(0);
            int r = org.lwjgl.vulkan.VK10.vkEnumerateDeviceExtensionProperties(
                    physicalDevice, (CharSequence) null, pCount, null);
            if (r != org.lwjgl.vulkan.VK10.VK_SUCCESS) {
                throw new IllegalStateException("vkEnumerateDeviceExtensionProperties failed: " + r);
            }
            boolean ext = false;
            int count = pCount.get(0);
            if (count > 0) {
                org.lwjgl.vulkan.VkExtensionProperties.Buffer exts =
                        org.lwjgl.vulkan.VkExtensionProperties.calloc(count, stack);
                java.nio.IntBuffer pCount2 = stack.ints(count);
                org.lwjgl.vulkan.VK10.vkEnumerateDeviceExtensionProperties(
                        physicalDevice, (CharSequence) null, pCount2, exts);
                for (int i = 0; i < pCount2.get(0); i++) {
                    if (EXTSampleLocations.VK_EXT_SAMPLE_LOCATIONS_EXTENSION_NAME.equals(exts.get(i).extensionNameString())) {
                        ext = true;
                        break;
                    }
                }
            }

            if (!ext) {
                extensionPresent = false;
                supported = false;
                LOGGER.info("[GaussianAA] VK_EXT_sample_locations NO presente en el device (flag={}) -> muestreo vanilla", active);
                return;
            }
            extensionPresent = true;

            // 2) Propiedades: counts (contiene 1-bit?), grid max, rango de coordenadas.
            VkPhysicalDeviceSampleLocationsPropertiesEXT props =
                    VkPhysicalDeviceSampleLocationsPropertiesEXT.calloc(stack);
            props.sType$Default();
            VkPhysicalDeviceProperties2 props2 = VkPhysicalDeviceProperties2.calloc(stack);
            props2.sType$Default();
            props2.pNext(props.address());
            VK11.vkGetPhysicalDeviceProperties2(physicalDevice, props2);

            int counts = props.sampleLocationSampleCounts();
            boolean oneBit = (counts & VK11.VK_SAMPLE_COUNT_1_BIT) != 0;
            java.nio.FloatBuffer rangeBuf = props.sampleLocationCoordinateRange();
            coordMin = rangeBuf.get(0);
            coordMax = rangeBuf.get(1);

            supported = oneBit;
            int gridW = props.maxSampleLocationGridSize().width();
            int gridH = props.maxSampleLocationGridSize().height();
            LOGGER.info(
                    "[GaussianAA] probe VK_EXT_sample_locations: ext=true counts=0x{} maxGrid={}x{} range=[{},{}] variable={} counts1ppp={} -> supported={} (flag={})",
                    Integer.toHexString(counts), gridW, gridH, coordMin, coordMax,
                    props.variableSampleLocations(), oneBit, supported, active);
            if (active && !supported) {
                LOGGER.warn("[GaussianAA] flag ON pero el device NO soporta sample locations -> muestreo vanilla");
            } else if (active) {
                // [DELTA PlaneEdgeAA 2026-10-14] El mensaje decia "+ jitter temporal global
                // acotado" pero el jitter esta APAGADO a proposito (movia la muestra 0 fuera
                // del centro del pixel; ver advanceFrame). Log honesto:
                LOGGER.info("[GaussianAA] sample locations CUSTOM activas: patron propio con la MUESTRA 0 "
                        + "EN EL CENTRO del pixel (0.5,0.5), sin jitter (el readout sin AA del resolve "
                        + "debe ser el centro exacto)");
            }

            // [DELTA v13] DIAGNOSTICO del RESOLVE de depth: RenderPass.createRenderPassMsaa usa
            // VK_RESOLVE_MODE_AVERAGE_BIT hardcodeado para la depth. Si AVERAGE (0x8) NO esta en
            // supportedDepthResolveModes, ese resolve es ILEGAL => la depth resuelta sale con
            // ruido => el clasificador de cumulos dispara en cada costura coplanar (la rejilla).
            try {
                org.lwjgl.vulkan.VkPhysicalDeviceDepthStencilResolveProperties dsr =
                        org.lwjgl.vulkan.VkPhysicalDeviceDepthStencilResolveProperties.calloc(stack);
                dsr.sType$Default();
                VkPhysicalDeviceProperties2 dsrP2 = VkPhysicalDeviceProperties2.calloc(stack);
                dsrP2.sType$Default();
                dsrP2.pNext(dsr.address());
                VK11.vkGetPhysicalDeviceProperties2(physicalDevice, dsrP2);
                int depthModes = dsr.supportedDepthResolveModes();
                LOGGER.info("[GaussianAA] depth resolve support: depthModes=0x{} stencilModes=0x{} AVERAGE_en_depth={}",
                        Integer.toHexString(depthModes),
                        Integer.toHexString(dsr.supportedStencilResolveModes()),
                        (depthModes & org.lwjgl.vulkan.VK12.VK_RESOLVE_MODE_AVERAGE_BIT) != 0);
            } catch (Throwable t) {
                LOGGER.warn("[GaussianAA] no se pudo consultar el depth resolve: {}", t.toString());
            }
        } catch (Throwable t) {
            supported = false;
            LOGGER.warn("[GaussianAA] probe fallo ({}), fallback a muestreo vanilla", t.toString());
        }
    }

    /**
     * true si las SAMPLE LOCATIONS CUSTOM estan en uso (gate de la plomeria: flag de
     * compatibilidad de las imagenes de depth, dynamic state de los pipelines y el set por
     * frame).
     *
     * [DELTA PlaneEdgeAA 2026-10-14] Incluye los modos MSAA del MENU (Bajo/Alto): sin esto
     * el driver aplica su patron ESTANDAR (sin ninguna muestra en el centro del pixel) y el
     * readout sin AA del resolve se desplaza +0.25px => linea sutil en cada costura de
     * bloque. Con el gate abierto, el patron es NUESTRO (muestra 0 en el centro).
     */
    public static boolean enabled() {
        return supported && (GaussianAA.active() || net.vulkanmod.render.aa.AaOptions.msaa());
    }

    /**
     * [DELTA] (2026-10-13): soporte del DEVICE para VK_EXT_sample_locations, independiente
     * del flag/nivel. La extension de device se habilita con ESTO (no con enabled()): asi
     * vkCmdSetSampleLocationsEXT siempre es resoluble y activar MSAA no crashea con NPE.
     */
    public static boolean deviceSupported() {
        return supported;
    }

    /**
     * Lee y clampa el flag organellium.render.aaSamples (default 4): solo 2 o 4
     * son validos; cualquier otro valor (o parseo fallido) => 4. Puro (sin gate
     * de supported) para poder testear el clamp sin dispositivo Vulkan.
     */
    public static int parseSampleCount() {
        String raw = System.getProperty("organellium.render.aaSamples", "4");
        int n;
        try {
            n = Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return MAX_SAMPLES;
        }
        // [DELTA 2026-10-15] 8 tambien es valido (MAX_SAMPLES=4 sigue siendo el FALLBACK).
        return (n == 2 || n == 4 || n == 8) ? n : MAX_SAMPLES;
    }

    /**
     * Samples MSAA por frame: el flag aaSamples (2|4) solo si el Gaussian AA esta
     * habilitado (probe + flag maestro); si no 1 (camino vanilla byte-identico).
     */
    public static int msaaSamples() {
        // [DELTA 2026-10-14] Camino SSAA (aaSpatial >= 2): el framebuffer Sx es 1x sample y
        // las sub-posiciones las da el propio supermuestreo, no el MSAA.
        if (net.vulkanmod.render.aa.AaOptions.supersampleOverride() > 1) {
            return 1;
        }
        // [DELTA v13] Modos MSAA del menu (2x/4x): N muestras del mismo instante con el
        // patron ESTANDAR del driver (sin sample-locations custom => enabled() sigue false).
        int menu = net.vulkanmod.render.aa.AaOptions.msaaSamples();
        if (menu > 1) {
            return menu;
        }
        return enabled() ? parseSampleCount() : 1;
    }

    /** VK_SAMPLE_COUNT_X_BIT correspondiente a un conteo de samples (1|2|4). */
    public static int samplesBit(int samples) {
        return switch (samples) {
            case 2 -> VK11.VK_SAMPLE_COUNT_2_BIT;
            // [DELTA 2026-10-15] 8 muestras (nivel "Muy alto"). El device lo soporta: el probe
            // reporta counts=0x1f (1|2|4|8|16). El patron custom de 8 posiciones existe
            // (BASE8_*), asi que NO se cae al patron estandar del driver (que reintroduce la
            // linea en las costuras: sin muestra en el centro el readout se desplaza +0.25px).
            case 8 -> VK11.VK_SAMPLE_COUNT_8_BIT;
            case MAX_SAMPLES -> VK11.VK_SAMPLE_COUNT_4_BIT;
            default -> VK11.VK_SAMPLE_COUNT_1_BIT;
        };
    }

    /** VK_SAMPLE_COUNT_X_BIT del conteo activo (msaaSamples()). */
    public static int msaaSamplesBit() {
        return samplesBit(msaaSamples());
    }

    /**
     * Nuevo jitter GLOBAL del frame: offset aleatorio uniforme en
     * [-JITTER_AMPLITUDE, +JITTER_AMPLITUDE] en x e y, SUMADO a todas las
     * posiciones del patron (envuelto modulo 1 y clampado al rango del device).
     * Ciclado temporal SIN saltos de media pantalla.
     */
    public static void advanceFrame() {
        // [DELTA PlaneEdgeAA 2026-10-14] JITTER OFF. El jitter movia TODAS las posiciones
        // del patron (incluida la muestra 0) => el readout SIN AA dejaba de ser el centro
        // del pixel y volvia la linea en las costuras (ademas de parpadear frame a frame).
        // El eje temporal ya estaba MEDIDO como sin aporte (docs/architecture/aa-gaussian.md:
        // "el eje TEMPORAL no aporta y RESTA"). Se conserva el metodo para no romper el
        // flujo del frame ni la instrumentacion.
        jitterX = 0.0f;
        jitterY = 0.0f;
    }

    /** Patron base puro X de la muestra `i` para un conteo de samples (2|4|8). */
    public static float baseX(int i, int samples) {
        if (samples == 2) {
            return BASE2_X[i];
        }
        if (samples == 8) {
            return BASE8_X[i & 7];
        }
        return BASE4_X[i & 3];
    }

    /** Patron base puro Y de la muestra `i` para un conteo de samples (2|4|8). */
    public static float baseY(int i, int samples) {
        if (samples == 2) {
            return BASE2_Y[i];
        }
        if (samples == 8) {
            return BASE8_Y[i & 7];
        }
        return BASE4_Y[i & 3];
    }

    /** Posicion X ACTUAL (base + jitter del frame, modulo 1, clamp) de la muestra i. */
    public static float sampleX(int i, int samples) {
        return wrapClamp(baseX(i, samples) + jitterX);
    }

    /** Posicion Y ACTUAL (base + jitter del frame, modulo 1, clamp) de la muestra i. */
    public static float sampleY(int i, int samples) {
        return wrapClamp(baseY(i, samples) + jitterY);
    }

    /** Modulo 1 (resultado en [0,1)) y luego clamp al rango seguro del device. */
    private static float wrapClamp(float v) {
        float wrapped = v - (float) Math.floor(v);
        float min = coordMin;
        float max = Math.min(coordMax, COORD_SAFE_MAX);
        return Math.max(min, Math.min(max, wrapped));
    }

    /**
     * VkSampleLocationsInfoEXT del frame para el conteo activo: grid 1x1,
     * sampleLocationsPerPixel = spp-bit, count = spp (VU-01527), posiciones =
     * patron base + jitter global actual.
     */
    public static VkSampleLocationsInfoEXT fillInfo(MemoryStack stack) {
        int spp = msaaSamples();
        VkSampleLocationsInfoEXT info = VkSampleLocationsInfoEXT.calloc(stack);
        info.sType$Default();
        info.sampleLocationsPerPixel(samplesBit(spp));
        info.sampleLocationGridSize(e -> {
            e.width(1);
            e.height(1);
        });
        VkSampleLocationEXT.Buffer locations = VkSampleLocationEXT.calloc(spp, stack);
        for (int i = 0; i < spp; i++) {
            locations.get(i).x(sampleX(i, spp));
            locations.get(i).y(sampleY(i, spp));
        }
        info.pSampleLocations(locations);
        // LWJGL 3.3.3 NO expone setter instance de sampleLocationsCount (lo deriva del
        // buffer/grid) -> escritura explicita via accessor estatico para garantizar
        // count = spp x gridW x gridH = spp x 1 x 1 (VU-01527).
        VkSampleLocationsInfoEXT.nsampleLocationsCount(info.address(), spp);
        return info;
    }
}
