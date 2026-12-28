// [DELTA] CULLING 2.0 (2026-12-20) - F6: UNA profundidad/Hi-Z por frame con sello de generacion.
package net.vulkanmod.render.culling;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * [DELTA] CULLING 2.0 (2026-12-20) - Contrato de profundidad del frame.
 *
 * <p>Un solo sitio publica que profundidad/Hi-Z es de que frame y que camara; `terrain_cull`,
 * bloom, DepthEdgeAA, TAA y niebla comparan el sello o declaran su propia fuente. Un dato de otra
 * generacion nunca se usa para ocultar. (o_-)</p>
 */
public final class FrameDepth {

    private static int generation;
    private static int publishedFrame = -1;
    private static boolean valid;
    private static boolean conservative;
    private static String conservativeReason = "";
    private static int width;
    private static int height;
    private static double camX, camY, camZ;
    private static final float[] VIEW_PROJ = new float[16];

    /**
     * [DELTA] CULLING 2.0 F6 (2026-12-20): de donde sale la profundidad de cada consumidor. El
     * contrato admite UNA fuente compartida y fuentes propias DECLARADAS con su motivo: el que
     * necesite otra resolucion/master del mismo frame la declara aqui y queda en el log una vez.
     * (o_-)
     */
    public enum Fuente {
        FRAME_DEPTH("frame_depth"),
        ESCENA_ACTUAL("escena_actual"),
        COPIA_POST("copia_post"),
        CASCADA_SOMBRA("cascada_sombra"),
        HIZ_CPU("hiz_cpu");

        public final String codigo;

        Fuente(String codigo) {
            this.codigo = codigo;
        }
    }

    private static final Map<String, String> CONSUMIDORES = new LinkedHashMap<>();

    private FrameDepth() {
    }

    /** Declara (una vez) la fuente de un consumidor de profundidad y la publica en el log. (o_-) */
    public static void usar(String nombre, Fuente fuente, String motivo) {
        boolean primera;
        synchronized (CONSUMIDORES) {
            primera = !CONSUMIDORES.containsKey(nombre);
            if (primera) {
                CONSUMIDORES.put(nombre, fuente.codigo + " | " + motivo);
            }
        }
        if (primera) {
            net.vulkanmod.Initializer.LOGGER.info(
                    "[cull] profundidad consumidor={} fuente={} motivo={}",
                    nombre, fuente.codigo, motivo);
        }
    }

    /** Copia del registro de consumidores (para tests / diagnostico). (o_-) */
    public static Map<String, String> consumidores() {
        synchronized (CONSUMIDORES) {
            return new LinkedHashMap<>(CONSUMIDORES);
        }
    }

    static void limpiarConsumidoresParaTest() {
        synchronized (CONSUMIDORES) {
            CONSUMIDORES.clear();
        }
    }

    /** El FrameDepth publicado es de ESTE frame del render (no de uno viejo y no conservador). (o_-) */
    public static boolean esDelFrame(int frame) {
        return valid && !conservative && publishedFrame == frame;
    }

    /** Publica la profundidad/heap del frame recien cerrado. (o_-) */
    public static void publish(int frame, boolean hizValido, int w, int h,
                               float[] viewProj16, double cameraX, double cameraY, double cameraZ,
                               boolean conservador, String motivo) {
        publishedFrame = frame;
        valid = hizValido;
        width = w;
        height = h;
        camX = cameraX;
        camY = cameraY;
        camZ = cameraZ;
        conservative = conservador;
        conservativeReason = motivo == null ? "" : motivo;
        if (viewProj16 != null) {
            System.arraycopy(viewProj16, 0, VIEW_PROJ, 0, Math.min(16, viewProj16.length));
        }
        generation++;
    }

    public static int generation() {
        return generation;
    }

    public static int publishedFrame() {
        return publishedFrame;
    }

    public static boolean valid() {
        return valid && !conservative;
    }

    public static boolean conservative() {
        return conservative;
    }

    public static String conservativeReason() {
        return conservativeReason;
    }

    public static int width() {
        return width;
    }

    public static int height() {
        return height;
    }

    public static double camX() {
        return camX;
    }

    public static double camY() {
        return camY;
    }

    public static double camZ() {
        return camZ;
    }

    public static float[] viewProj() {
        return VIEW_PROJ;
    }

    /** Fresco = del mismo frame (o del inmediatamente anterior en el anillo). (o_-) */
    public static boolean fresh(int currentFrame, int maxAgeFrames) {
        if (!valid || conservative || publishedFrame < 0) {
            return false;
        }
        int edad = currentFrame - publishedFrame;
        return edad >= 0 && edad <= maxAgeFrames;
    }

    public static void reset() {
        valid = false;
        publishedFrame = -1;
        conservative = false;
        conservativeReason = "";
    }

    static void resetForTest() {
        reset();
        generation = 0;
    }
}
