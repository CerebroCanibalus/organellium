// [DELTA] U1 (2026-10-12): Gaussian Antialiasing - decision del General Beria.
// Tecnica ORIGINAL de Bob Burrough (ThreatInteractive/GaussianAntialiasing, fork de
// bburrough, MIT/public domain - LEIDA del Codigo, no del README):
//   CameraJitter.cs -> mode "Equirectangular" (el default del autor): por frame,
//   azar entre 4 posiciones FIJAS (±0.25, ±0.25) pXel -> amplitud MINIMA discreta
//   (esa es la mitigacion del jitter, no esta en el README). El original usa16
//   camaras + shader que selecciona por-pixel (hash espacial+tiempo) entre los16
//   renders; el adaptativo single-render conserva la parte TEMPORAL: el frustum
//   muestrea en otra sub-posicion cada frame y la persistencia de vision promedia.
// Mecanismo EXACTO del autor: OBLICUIDAD del frustum = elementos m02/m12 de la
// matriz de proyeccion (mat[0,2]/mat[1,2]) -> shift CONSTANTE en NDC para todas
// las profundidades (una asymmetric frustum = la posicion de muestreo de cada pixel
// se mueve angularmente). ⊘translateLocal: era perspectiva-dependiente (w ~ 1/z)
// => la mano saltaba ~1px mientras el fondo casi no se movia = jitter visible +
// mal anti-aliasing (medido por el General en la primera version).
// Costo: cero (4 enteros + asignar2 floats por frame, sin passes ni shaders).
package net.vulkanmod.render.aa;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.ThreadLocalRandom;

public final class GaussianAA {

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");
    private static boolean logged;

    // [DELTA] (2026-10-13): snapshot del nivel MSAA del menu. El MSAA es estado de DEVICE
    // (swapchain + framebuffers samples=N + variantes de pipeline) -> se decide al arrancar
    // y se RE-LEE al recargar recursos (F3+T), NO en vivo.
    private static Boolean configMsaa;

    private static boolean configWantsMsaa() {
        if (configMsaa == null) {
            configMsaa = AaOptions.mode() >= AaOptions.MSAA2;
        }
        return configMsaa;
    }

    /** [DELTA] (2026-10-13): re-lee el nivel del menu; se llama al recargar recursos. */
    public static void reloadConfigLevel() {
        configMsaa = null;
    }

    /** Los 4 offsets del modo Equirectangular del autor: cuadrado de +/-0.25 pixel. */
    private static final float QUARTER_PIXEL = 0.25f;
    private static final float[] CORNER_X = {-QUARTER_PIXEL, QUARTER_PIXEL, QUARTER_PIXEL, -QUARTER_PIXEL};
    private static final float[] CORNER_Y = {-QUARTER_PIXEL, -QUARTER_PIXEL, QUARTER_PIXEL, QUARTER_PIXEL};

    private GaussianAA() {
    }

    /**
     * Flag de sesion organellium.render.gaussianAA (default false = kill-switch,
     * reforward en build.gradle.kts). Se lee por frame (costo ~ns) para que un test
     * pueda cambiarlo sin reiniciar la JVM.
     */
    public static boolean active() {
        boolean on = "true".equalsIgnoreCase(System.getProperty("organellium.render.gaussianAA", "false"));
        if (!logged) {
            logged = true;
            LOGGER.info("[GaussianAA] organellium.render.gaussianAA={} (v4: MSAA+sample locations como primario - ver [GaussianAA] MSAA activo; el temporal Equirectangular +/-0.25px con oblicuidad m02/m12 queda SOLO de fallback si el device no soporta sample locations)",
                    on);
        }
        return on;
    }

    /**
     * [DELTA v8] TAA activo = jitter sub-pixel + ACUMULADOR temporal (ruta Vsr.VTU, shader
     * vsr_upscale). Es lo que enciende el nivel de AA del menu (Off/Bajo/Medio/Alto). El
     * jitter SOLO debe correr si el acumulador corre: jitter sin acumulador = imagen
     * temblando (el bug historico "movia el cielo entre frames").
     */
    public static boolean taaActive() {
        // El flag legacy o cualquier nivel del menu (>= 1) => TAA.
        boolean on = active() || AaOptions.mode() >= AaOptions.DEPTH_EDGE;
        if (!loggedTaa) {
            loggedTaa = true;
            LOGGER.info("[GaussianAA] TAA (jitter + acumulador Vsr.VTU)={} (nivel menu={})",
                    on, AaOptions.mode());
        }
        return on;
    }

    private static volatile boolean loggedTaa;

    private static volatile boolean loggedTaaState;

    /**
     * [DELTA v8] Evidencia del TAA (sin depender de una captura): el backend resuelto debe
     * ser 3 (VTU) y la depth+historial deben estar bindeados. Si el AA "no se ve", esto dice
     * si la ruta corre o si el historial nunca se lleno.
     */
    public static void logTaaState(int resolvedBackend, boolean hasDepth, boolean hasHistory) {
        if (loggedTaaState || !hasHistory) {
            return;
        }
        loggedTaaState = true;
        LOGGER.info("[GaussianAA] TAA corriendo: backend resuelto={} (3=VTU) depth={} historial=OK",
                resolvedBackend, hasDepth);
    }
    /**
     * El indice de esquina del frame (0..3): patron exacto de CameraJitter.Update
     * (un Random.Range(0,4) por frame para h+v). El caller lo resuelve UNA vez y lo
     * proyecta a ambos ejes con offsetX/offsetY.
     */
    public static int nextCornerIndex() {
        return ThreadLocalRandom.current().nextInt(4);
    }

    /** Offset X para un indice de esquina. */
    public static float offsetX(int corner) {
        return CORNER_X[corner & 3];
    }

    /** Offset Y para un indice de esquina. */
    public static float offsetY(int corner) {
        return CORNER_Y[corner & 3];
    }
}
