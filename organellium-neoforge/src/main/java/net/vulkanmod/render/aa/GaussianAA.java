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
        // El flag legacy o cualquier nivel del menu (>= 1) => AA por seleccion (dither).
        boolean on = active() || AaOptions.mode() >= AaOptions.DEPTH_EDGE;
        if (!loggedTaa) {
            loggedTaa = true;
            int[] st = spatialTemporal();
            LOGGER.info("[GaussianAA] AA por SELECCION (dither, SIN promedio)={} nivel={} espacial={}x{} temporal={} supersample={}%",
                    on, AaOptions.mode(), st[0], st[0], st[1], supersampleScale());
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

    // ---------------------------------------------------------------------------------
    // [DELTA v10] Diseno nuevo (docs/architecture/aa-gaussian.md): 16 muestras =
    // SxS espacial x N temporal. Estas son las 16 POSICIONES REALES (detalle 2: el autor
    // usa Random.Range(0,4) = solo 4 esquinas con duplicados) y el dither ORDENADO
    // (detalle 1: el autor usa ruido blanco, que sobre textura da grano). Las consume el
    // resolve por SELECCION (no promedio).
    // ---------------------------------------------------------------------------------

    /** Cantidad de muestras del autor (16 = 4x4). */
    public static final int SAMPLES = 16;

    private static final float[] POS_X = new float[SAMPLES];
    private static final float[] POS_Y = new float[SAMPLES];

    static {
        for (int j = 0; j < 4; j++) {
            for (int i = 0; i < 4; i++) {
                int idx = j * 4 + i;
                // grid 4x4 ROTADO (cada fila desplazada 0.25 de celda) => mejor cobertura
                // que 4 esquinas. Unidades: PIXEL dentro del pixel, rango [-0.5, +0.5].
                POS_X[idx] = (i + 0.5f + j * 0.25f) / 4.0f - 0.5f;
                POS_Y[idx] = (j + 0.5f) / 4.0f - 0.5f;
            }
        }
    }

    /** Sub-posicion X (en px, [-0.5,+0.5]) de la muestra i (0..15). */
    public static float sampleX(int i) {
        return POS_X[i & (SAMPLES - 1)];
    }

    /** Sub-posicion Y (en px, [-0.5,+0.5]) de la muestra i (0..15). */
    public static float sampleY(int i) {
        return POS_Y[i & (SAMPLES - 1)];
    }

    /** Matriz de Bayer 4x4: dither ORDENADO (0..15) en vez de ruido blanco. */
    private static final int[] BAYER4 = {
            0, 8, 2, 10,
            12, 4, 14, 6,
            3, 11, 1, 9,
            15, 7, 13, 5,
    };

    /** Valor del dither ordenado (0..15) para el pixel (x,y). */
    public static int bayer4x4(int x, int y) {
        return BAYER4[(y & 3) * 4 + (x & 3)];
    }

    /**
     * [DELTA v10] Reparto espacial/temporal del nivel (diseno: Bajo=1x16, Medio=4x4,
     * Alto=16x1 -> ver docs/architecture/aa-gaussian.md). Hasta que existan el anillo de N
     * texturas y el render a Sx (RenderScale), se degrada a lo disponible. Override por
     * launch: -Dorganellium.render.aaSpatial=N -Dorganellium.render.aaTemporal=N.
     */
    public static int[] spatialTemporal() {
        // Override de sesion para pruebas: -Dorganellium.render.aaSpatial=N -D...aaTemporal=N.
        String sProp = System.getProperty("organellium.render.aaSpatial");
        String tProp = System.getProperty("organellium.render.aaTemporal");
        if (sProp != null || tProp != null) {
            return new int[]{Math.max(1, readInt("organellium.render.aaSpatial", 1)),
                    Math.max(1, readInt("organellium.render.aaTemporal", 4))};
        }

        // [DELTA v12] DATO DEL GENERAL (2026-10-13, medicion visual): el eje ESPACIAL entrega
        // el AA; el TEMPORAL no aporta y RESTA (los frames viejos = staleness). Coincide con
        // el autor original: PURAMENTE ESPACIAL (16 camaras del mismo instante).
        //   Off   = sin AA
        //   1 Bajo  = 2x · 2x2 espacial = 4 muestras   (4x pixeles)
        //   2 Medio = 3x · 3x3 espacial = 9 muestras   (9x pixeles)
        //   3 Alto  = 4x · 4x4 espacial = 16 muestras  (16x pixeles, la tecnica del autor)
        switch (AaOptions.mode()) {
            case AaOptions.DEPTH_EDGE:
                return new int[]{2, 1};   // Bajo
            case AaOptions.MSAA2:
                return new int[]{3, 1};   // Medio
            case AaOptions.MSAA4:
                return new int[]{4, 1};   // Alto
            default:
                return new int[]{1, 1};   // Off
        }
    }

    /**
     * [DELTA v12] Supermuestreo del nivel (Sx, en %): SxS sub-posiciones ESPACIALES del
     * mismo instante. Sin supersampling no hay muestras espaciales (a 1x las sub-posiciones
     * caen dentro del mismo texel). El temporal NO lo necesita (son frames previos a 1x).
     */
    public static int supersampleScale() {
        if (System.getProperty("organellium.render.aaSpatial") != null) {
            int nS = readInt("organellium.render.aaSpatial", 1);
            return nS >= 4 ? 400 : nS >= 3 ? 300 : nS >= 2 ? 200 : 100;
        }
        switch (AaOptions.mode()) {
            case AaOptions.DEPTH_EDGE:
                return 200;
            case AaOptions.MSAA2:
                return 300;
            case AaOptions.MSAA4:
                return 400;
            default:
                return 100;
        }
    }

    private static int readInt(String key, int def) {
        try {
            return Integer.parseInt(System.getProperty(key, Integer.toString(def)));
        } catch (NumberFormatException e) {
            return def;
        }
    }
}
