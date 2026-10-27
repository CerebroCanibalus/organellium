// [DELTA] Organellium (2026-10-15) - Modificado sobre Volcanic (vendor net/vulkanmod): ver diff contra volcanic-upstream.

package net.vulkanmod.render.vtu;

import net.vulkanmod.Initializer;
import net.vulkanmod.vulkan.Renderer;
import net.vulkanmod.vulkan.Vulkan;
import org.joml.Matrix4f;

public final class VtuJitter {

    private static int phase;
    private static int phaseCount = 8;
    private static float pixelX, pixelY;
    private static float prevPixelX, prevPixelY;
    private static int targetWidth, targetHeight;

    private VtuJitter() {
    }

    public static void applyToWorldProjection(Matrix4f worldProjection) {
        prevPixelX = pixelX;
        prevPixelY = pixelY;

        // [DELTA 2026-10-14] NO JITTER en el camino MSAA: su resolve NO acumula historia, asi
        // que las sub-posiciones no las consume nadie => el jitter solo hace TEMBLAR la imagen
        // +-0.5px por frame (el bug historico "movia el cielo entre frames"). En costuras de
        // alto contraste (cada borde de bloque) eso se ve como lineas parpadeando = "rejilla",
        // y ademas mata la percepcion del AA fino. CONTAMINO TODAS las pruebas de MSAA: con el
        // menu != Off, taaActive() dejaba el backend en VTU => wanted=true => jitter activo
        // aunque el resolve MSAA no acumulara. Los caminos VSR/VTU y TAA SI acumulan: intactos.
        if (net.vulkanmod.render.aa.AaOptions.msaa()) {
            phase = 0;
            pixelX = 0.0f;
            pixelY = 0.0f;
            return;
        }

        int width = 0;
        int height = 0;

        Renderer renderer = Renderer.getInstance();
        if (renderer != null && renderer.getMainPass() != null) {
            width = renderer.getMainPass().renderTargetWidth();
            height = renderer.getMainPass().renderTargetHeight();
        }

        targetWidth = width;
        targetHeight = height;

        // [DELTA v8] wanted se decide con el backend RESUELTO (Vsr.resolvedBackend), NO con
        // CONFIG.vsrBackend crudo: updateVsrState puede degradar VTU->FSR1 (sin acumulador)
        // y si igual jittereabamos => imagen temblando SIN AA (bug historico).
        boolean wanted = net.vulkanmod.render.vsr.Vsr.resolvedBackend() == net.vulkanmod.render.vsr.Vsr.VTU;

        if (width <= 0 || height <= 0) {
            phase = 0;
            pixelX = 0.0f;
            pixelY = 0.0f;
            return;
        }

        // [DELTA v12] Modos EXPERIMENTALES del menu (AaOptions nivel 4/5): el jitter del
        // frustum manda sobre el backend VSR, para poder probar los 4 modos 1:1 con
        // CameraJitter del autor. Se aplica ANTES del branch de VTU para que el modo gane.
        if (net.vulkanmod.render.aa.AaOptions.frustumJitter()
                && !net.vulkanmod.render.aa.GaussianAASampleLocations.enabled()) {
            applyFrustumJitter(worldProjection, width, height);
            return;
        }

        if (!wanted) {
            // [DELTA] U1 R3: Gaussian Antialiasing (tecnica de Bob Burrough, ver
            // net/vulkanmod/render/aa/GaussianAA). JERARQUIA: si el device soporta
            // VK_EXT_sample_locations (muestreo ESPATIAL real por pixel, no mueve la
            // imagen), el jitter temporal de la proyeccion NO aplica (era el que
            // movia el cielo entre frames); el oblicuo m02/m12 queda SOLO como
            // fallback temporal cuando el device no soporta sample locations.
            if (net.vulkanmod.render.aa.GaussianAA.active()
                    && !net.vulkanmod.render.aa.GaussianAASampleLocations.enabled()) {
                applyFrustumJitter(worldProjection, width, height);
            } else {
                phase = 0;
                pixelX = 0.0f;
                pixelY = 0.0f;
            }
            return;
        }

        phaseCount = resolvePhaseCount(width);
        phase = (phase + 1) % phaseCount;

        // [DELTA v9] +-0.5px: cobertura completa del pixel.
        pixelX = halton(phase + 1, 2) - 0.5f;
        pixelY = halton(phase + 1, 3) - 0.5f;

        // [DELTA v8] Metodo CORRECTO del autor (CameraJitter.SetObliqueness): OBLICUIDAD
        // del frustum = elemento m20/m21 de la matriz de proyeccion (coef. de z en clip.x/y)
        // => shift CONSTANTE en NDC a TODA profundidad.
        // OJO: JOML es m<col><fila>; el autor escribe mat[0,2] en Unity (que indexa
        // [fila,col]) => el MISMO elemento es m20 en JOML. El port puso m02 (= coef. de x
        // en clip.z, o sea deformaba la DEPTH) => el frustum NO se movia => los frames
        // jitterizados eran IDENTICOS => el acumulador promediaba lo mismo => CERO AA.
        worldProjection.m20(2.0f * pixelX / width);
        worldProjection.m21(-2.0f * pixelY / height);
    }

    private static final float[] FRUSTUM_OFFSET = new float[2];

    /**
     * [DELTA v12] Aplica el jitter del frustum del frame segun el modo de AaOptions
     * (Equirectangular / Random / Gaussian / Radial, 1:1 con CameraJitter del autor).
     * OBLICUIDAD del frustum = m20/m21 (JOML m<col><fila>) => shift constante en NDC a
     * toda profundidad.
     */
    private static void applyFrustumJitter(Matrix4f worldProjection, int width, int height) {
        net.vulkanmod.render.aa.GaussianAA.nextFrustumOffset(FRUSTUM_OFFSET);
        pixelX = FRUSTUM_OFFSET[0];
        pixelY = FRUSTUM_OFFSET[1];
        // Unidades: 1/(width/2) = 2/width = NDC de 1 pixel (SetObliqueness del autor).
        worldProjection.m20(2.0f * pixelX / width);
        worldProjection.m21(-2.0f * pixelY / height);
    }

    private static float halton(int index, int base) {
        float f = 1.0f;
        float r = 0.0f;

        for (int i = index; i > 0; i /= base) {
            f /= base;
            r += f * (i % base);
        }

        return r;
    }

    private static int resolvePhaseCount(int renderWidth) {
        int outputWidth = 0;

        try {
            outputWidth = Vulkan.getSwapChain().getWidth();
        } catch (Throwable ignored) {
        }

        if (renderWidth <= 0 || outputWidth <= 0) {
            return 8;
        }

        float ratio = (float) outputWidth / renderWidth;
        return Math.max(8, Math.min(64, (int) Math.ceil(8.0f * ratio * ratio)));
    }

    public static int phase() {
        return phase;
    }

    public static int phaseCount() {
        return phaseCount;
    }

    public static float pixelX() {
        return pixelX;
    }

    public static float pixelY() {
        return pixelY;
    }

    public static float prevPixelX() {
        return prevPixelX;
    }

    public static float prevPixelY() {
        return prevPixelY;
    }

    public static int targetWidth() {
        return targetWidth;
    }

    public static int targetHeight() {
        return targetHeight;
    }
}
