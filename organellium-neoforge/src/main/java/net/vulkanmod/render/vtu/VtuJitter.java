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

        if (!wanted) {
            // [DELTA] U1 R3: Gaussian Antialiasing (tecnica de Bob Burrough, ver
            // net/vulkanmod/render/aa/GaussianAA). JERARQUIA: si el device soporta
            // VK_EXT_sample_locations (muestreo ESPATIAL real por pixel, no mueve la
            // imagen), el jitter temporal de la proyeccion NO aplica (era el que
            // movia el cielo entre frames); el oblicuo m02/m12 queda SOLO como
            // fallback temporal cuando el device no soporta sample locations.
            if (net.vulkanmod.render.aa.GaussianAA.active()
                    && !net.vulkanmod.render.aa.GaussianAASampleLocations.enabled()) {
                int corner = net.vulkanmod.render.aa.GaussianAA.nextCornerIndex();
                pixelX = net.vulkanmod.render.aa.GaussianAA.offsetX(corner);
                pixelY = net.vulkanmod.render.aa.GaussianAA.offsetY(corner);
                // Unidades:1/(width/2) =2/width = NDC de1 pixel (SetObliqueness del autor).
                // [DELTA v8] m20/m21 (NO m02/m12): JOML es m<col><fila>; el termino oblicuo
                // (coef. de z en clip.x) es m20. m02 deformaba la depth y NO movia la imagen.
                worldProjection.m20(2.0f * pixelX / width);
                worldProjection.m21(-2.0f * pixelY / height);
            } else {
                phase = 0;
                pixelX = 0.0f;
                pixelY = 0.0f;
            }
            return;
        }

        phaseCount = resolvePhaseCount(width);
        phase = (phase + 1) % phaseCount;

        // [DELTA v9] +-0.5px: cobertura COMPLETA del pixel. Ahora si es seguro: el lazo
        // del historial esta cerrado (el acumulador promedia de verdad), asi que la
        // cobertura grande da AA real sin el temblor de "blend de 2 frames".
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
