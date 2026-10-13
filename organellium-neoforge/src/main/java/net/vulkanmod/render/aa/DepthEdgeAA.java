// [DELTA] DepthEdgeAA (2026-10-12): post-pass de AA guiado por profundidad en el
// present fullscreen (flag organellium.render.depthEdgeAA, default false, solo
// backend=vulkan). La depth RESUELTA 1x del target offscreen clasifica bordes
// geometricos y el shader depth_edge_present suaviza SOLO ahi: caras planas
// (solo textura) y GUI quedan intactos. Motivo: con MSAA 4x quedan puntitos/beads
// en los seams de bloques a distancia (peticion explicita: "calcular los bordes y
// no bordes por bloque con un buffer de profundidad").
//
// Medida de borde (espejo exacto en depth_edge_present.fsh):
//   ratio = |segunda diferencia| / (|gradiente| + ruido)
// El ratio es ADIMENSIONAL => umbral estable a cualquier distancia (la intencion
// del spec) y da ~0 en superficies lisas; la primera diferencia sola (maxDeltaVecino
// del spec) dispara en vision rasante (el plano del suelo cambia depth rapido por
// pixel y habria borroso en casi toda la pantalla). Consecuencia: NO hace falta
// linealizacion ni uNear/uFar (otra desviacion documentada del spec).
//
// Todo lo de aca es puro (sin Vulkan, sin LWJGL) para testearlo en DepthEdgeAATest.
package net.vulkanmod.render.aa;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

public final class DepthEdgeAA {

    public static final String FLAG = "organellium.render.depthEdgeAA";
    public static final String T0_FLAG = "organellium.render.depthEdgeAA.t0";
    public static final String T1_FLAG = "organellium.render.depthEdgeAA.t1";

    /** Rampa por defecto de la mascara sobre el ratio (0 = plana, 1 = step tipico). */
    public static final float DEFAULT_T0 = 0.3f;
    public static final float DEFAULT_T1 = 0.8f;

    /**
     * Piso de ruido del ratio: ~33 ULP de D32_SFLOAT en [0.5,1] (la depth del
     * target offscreen es D32_SFLOAT, ver DefaultMainPass.resolveMainFramebuffer).
     * Sin el, la precision del depth levanta mascara en caras planas.
     */
    public static final float NOISE_FLOOR = 2.0e-6f;

    /**
     * Cielo: el clear depth es exactamente 1.0f (VRenderSystem.DEFAULT_DEPTH_VALUE)
     * y el AVERAGE MSAA de muestras 1.0 sigue siendo exacto. Cualquier geometry
     * dentro del render distance queda por debajo (en 512 bloques, d ~ 0.99995).
     */
    public static final float SKY_DEPTH = 0.9999999f;

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");
    private static volatile boolean logged;
    private static volatile boolean loggedPath;
    private static volatile boolean loggedFailure;

    private DepthEdgeAA() {
    }

    /** Parse del flag de sesion (acepta true sin importar mayusculas ni espacios). */
    public static boolean parseFlag(String raw) {
        return "true".equalsIgnoreCase(raw == null ? "" : raw.trim());
    }

    public static boolean flagOn() {
        return parseFlag(System.getProperty(FLAG, "false"));
    }

    public static boolean backendVulkan() {
        return "vulkan".equalsIgnoreCase(System.getProperty("organellium.render.backend", "gl"));
    }

    /**
     * Gate unico de la feature: flag ON + backend vulkan (con gl = no-op, camino
     * vanilla). Se lee por frame (costo ~ns) y loguea one-shot al activar.
     */
    public static boolean active() {
        boolean on = flagOn();
        if (!logged) {
            logged = true;
            if (!on) {
                LOGGER.info("[DepthEdgeAA] {}=false (default OFF, camino vanilla byte-identico)", FLAG);
            } else if (!backendVulkan()) {
                LOGGER.info("[DepthEdgeAA] flag ON pero organellium.render.backend != vulkan -> no-op");
            } else {
                float[] t = thresholds();
                LOGGER.info("[DepthEdgeAA] activo: bordes por depth resuelta 1x, t0={} t1={} floor={} sky>={} (solo el pass present; GUI y caras planas intactas)",
                        t[0], t[1], NOISE_FLOOR, SKY_DEPTH);
            }
        }
        return on && backendVulkan();
    }

    /** One-shot: el flag forzo el path offscreen aunque renderScale==100. */
    public static void logPathForced(int scale) {
        if (loggedPath) {
            return;
        }
        loggedPath = true;
        LOGGER.info("[DepthEdgeAA] path offscreen forzado (renderScale={} -> scaledFramebuffer + present con depth resuelta)",
                scale);
    }

    /** One-shot: fallo al construir depth_edge_present -> fallback al blit normal. */
    public static void logPipelineFailure(Throwable t) {
        if (loggedFailure) {
            return;
        }
        loggedFailure = true;
        LOGGER.error("[DepthEdgeAA] no se pudo construir el pipeline depth_edge_present ({}); fallback a render_scale_blit",
                t.toString());
    }

    /** {t0, t1} efectivos (flag -> default, con validacion y orden). */
    public static float[] thresholds() {
        return resolveThresholds(System.getProperty(T0_FLAG), System.getProperty(T1_FLAG));
    }

    /**
     * Resuelve los umbrales a partir de los crudos del sistema: parse fallido o
     * fuera de [0,1) => default; t0 >= t1 (rampa invalida) => ambos defaults.
     * Puro para poder testearlo sin JVM de juego.
     */
    public static float[] resolveThresholds(String rawT0, String rawT1) {
        float t0 = parseFloatOrDefault(rawT0, DEFAULT_T0);
        float t1 = parseFloatOrDefault(rawT1, DEFAULT_T1);

        if (!(t0 >= 0.0f && t0 < 1.0f)) {
            t0 = DEFAULT_T0;
        }
        if (!(t1 >= 0.0f && t1 < 1.0f)) {
            t1 = DEFAULT_T1;
        }
        if (t0 >= t1) {
            t0 = DEFAULT_T0;
            t1 = DEFAULT_T1;
        }

        return new float[]{t0, t1};
    }

    private static float parseFloatOrDefault(String raw, float def) {
        if (raw == null) {
            return def;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Ratio de borde (espejo del shader). laplacian/gradient ya normalizados. */
    public static float edgeRatio(float laplacian, float gradient) {
        float denom = gradient + NOISE_FLOOR;
        if (!(denom > 0.0f)) {
            return 0.0f;
        }
        return laplacian / denom;
    }

    /** smoothstep(t0, t1, ratio) puro (espejo del shader). */
    public static float mask(float ratio, float t0, float t1) {
        if (!(t0 < t1)) {
            return 0.0f;
        }
        float t = (ratio - t0) / (t1 - t0);
        if (!(t > 0.0f)) {
            return 0.0f;
        }
        if (t >= 1.0f) {
            return 1.0f;
        }
        return t * t * (3.0f - 2.0f * t);
    }

    /** Sky guard: el horizonte lo maneja el MSAA, no se mezcla con el fondo. */
    public static boolean isSky(float depth) {
        return depth >= SKY_DEPTH;
    }
}
