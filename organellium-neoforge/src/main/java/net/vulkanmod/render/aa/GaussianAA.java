// [DELTA] U1 (2026-10-12): Gaussian Antialiasing - decision del General Beria.
// Tecnica de Bob Burrough (ThreatInteractive/GaussianAntialiasing, fork de bburrough,
// MIT/public domain): en vez de muestrear la geometria en el CENTRO exacto de cada
// pixel (jaggies), se muestrea un punto ALEATORIO dentro del pixel; la persistencia
// de vision promedia los bordes entre frames -> suavizado perceptual con COSTO CERO
// (por frame: 2 floats aleatorios + un translateLocal sobre la proyeccion).
// Implementacion: jitter aleatorio por frame en la proyeccion del MUNDO, en el mismo
// punto de inyeccion que VtuJitter (GameRendererJitterMixin -> renderLevel). Solo
// aplica sin render-scale VTU (el VTU ya jitea con Halton para su reconstruccion;
// sumar jitter aleatorio romperia su reproject history). Reemplaza al FXAA de
// radiance y al SMAA muerto (archivado) como AA del renderer unificado (ADR 0014).
package net.vulkanmod.render.aa;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.concurrent.ThreadLocalRandom;

public final class GaussianAA {

    private static final Logger LOGGER = LogManager.getLogger("Volcanic");
    private static boolean logged;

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
            LOGGER.info("[GaussianAA] organellium.render.gaussianAA={} (jitter aleatorio por frame en la proyeccion del mundo; costo cero, suavizado por persistencia de vision)",
                    on);
        }
        return on;
    }

    /** Jitter sub-pixel en X, rango [-0.5, 0.5) pixel (uniforme). */
    public static float nextJitterX() {
        return ThreadLocalRandom.current().nextFloat() - 0.5f;
    }

    /** Jitter sub-pixel en Y, rango [-0.5, 0.5) pixel (uniforme). */
    public static float nextJitterY() {
        return ThreadLocalRandom.current().nextFloat() - 0.5f;
    }
}
