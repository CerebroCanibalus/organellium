// [DELTA] L3-Vulkan: flags y parametros de glow/bloom (post-proceso Dual-Kawase sobre el
// backend VULKAN, canonico).
//
// [DELTA] S4-decies-quater (2026-11-21, pedido del General): **EL BLOOM PASA A ON POR DEFECTO** y con
// parametros de "muy suave": entra solo lo que de verdad es una FUENTE (umbral 0,70 del canal mas alto)
// con ganancia baja y el radio LARGO de 5 niveles (un halo ancho y tenue, no un cerco). El GLOW (radio
// chico, umbral alto) sigue OFF: es otro efecto.
//
// DOS CAMBIOS DE FONDO, los dos por landmines ya pagadas:
//   1. LOS FLAGS PASAN POR `OrganelliumFlags` (el `-D` explicito MANDA y, si no hay -D, el archivo del
//      jugador `config/organellium-engine.properties`). Con `System.getProperty` a secas el flag no lo
//      apagaba `-ExtraCfg` y un A/B acababa midiendo DOS VECES el mismo camino (landmine 160).
//   2. SE LEEN UNA VEZ (campos estaticos): `EngineAutoConfig.readUserValue` lee el fichero ENTERO en
//      cada llamada, y esto se consulta por frame. Un `readAllLines` por frame no se negocia.
//
// CON LOS FLAGS APAGADOS el present queda BYTE-IDENTICO a no tener post (no se corre ningun pase de
// mas): `KawaseOptions.active()` es el unico gate y esta en `DefaultMainPass`.
package net.vulkanmod.render.post;

import team.visceral.organellium.glue.config.OrganelliumFlags;

import java.util.Locale;

public final class KawaseOptions {

    // Kill-switch de cada efecto. GLOW: default OFF. BLOOM: default ON (ver la cabecera).
    public static final String GLOW_FLAG = "organellium.render.glow";
    public static final String BLOOM_FLAG = "organellium.render.bloom";

    // Perillas de calibracion (float). Ganancia = intensidad; umbral = brillo minimo que entra.
    public static final String GLOW_GAIN_FLAG = "organellium.render.glow.gain";
    public static final String BLOOM_GAIN_FLAG = "organellium.render.bloom.gain";
    public static final String GLOW_THRESHOLD_FLAG = "organellium.render.glow.threshold";
    public static final String BLOOM_THRESHOLD_FLAG = "organellium.render.bloom.threshold";

    // Niveles de la cadena de Dual-Kawase => RADIO del blur (~2^niveles texeles del nivel 0).
    // GLOW = radio CHICO (nucleo brillante cerca de la fuente); BLOOM = radio MAYOR (halo suave).
    // Constantes de compilacion: cambiarlas reasigna los render targets (no se calibra en vivo).
    public static final int GLOW_LEVELS = 3;
    public static final int BLOOM_LEVELS = 5;

    // Defaults. GLOW: umbral ALTO (solo lo realmente brillante) + ganancia media.
    //
    // BLOOM: **LOS HECHOS MEDIDOS, sin teoria** (escena `halos`, medianoche, antorchas de redstone y
    // alma; cuatro corridas el 21-11):
    //   * `umbral=0`: la cadena LAVA la imagen entera (luma media 0,931 con ganancia 4) => el pase
    //     corre, lee la escena, el compuesto se aplica y la captura del banco SI contiene el post.
    //   * `umbral=0,70`, `0,45` y `0,18`, INCLUSO con ganancia 4: resultado EXACTAMENTE negro (media
    //     0,08670 contra 0,08673 del brazo apagado; perfil radial identico al bit).
    // O sea: **cualquier umbral > 0 deja de pasar**, y eso NO es una escala mal elegida (bajar de 0,70
    // a 0,18 no cambio nada). Esta ABIERTO: el instrumento es la GANANCIA NEGATIVA (pinta el atlas del
    // bloom ampliado |ganancia|x y sin escena; ver `clampGain` y `kawase_composite.fsh`).
    // El valor de abajo es PROVISIONAL hasta que ese instrumento diga si el atlas esta vacio o solo
    // tenue. En el PNG de la escena: maximo 0,760, p99 0,311, suelo sin luz 0,125.
    // OJO, EL AVISO SIGUE EN PIE (docs/plans/light-quality.md 2.5): un blur POST difumina la IMAGEN,
    // no solo la luz; el umbral es lo unico que separa "fuente" de "superficie muy iluminada".
    public static final float DEFAULT_GLOW_GAIN = 0.60f;
    public static final float DEFAULT_BLOOM_GAIN = 0.35f;
    public static final float DEFAULT_GLOW_THRESHOLD = 0.75f;
    public static final float DEFAULT_BLOOM_THRESHOLD = 0.18f;

    /**
     * LOS VALORES EFECTIVOS (`-D` > archivo del jugador > default), leidos UNA vez.
     *
     * <p>LOG: `KawasePostChain` publica `bloom=... umbral=... ganancia=...` al construir la cadena, o
     * sea que el valor efectivo sale en el log antes de mirar un solo pixel (landmine 131). (o_-)</p>
     */
    public static final boolean GLOW_ON = OrganelliumFlags.getBoolean(GLOW_FLAG, false);
    public static final boolean BLOOM_ON = OrganelliumFlags.getBoolean(BLOOM_FLAG, true);
    public static final float GLOW_GAIN_EF = clampGain(OrganelliumFlags.getFloat(GLOW_GAIN_FLAG, DEFAULT_GLOW_GAIN));
    public static final float BLOOM_GAIN_EF = clampGain(OrganelliumFlags.getFloat(BLOOM_GAIN_FLAG, DEFAULT_BLOOM_GAIN));
    public static final float GLOW_THRESHOLD_EF = clampThreshold(
            OrganelliumFlags.getFloat(GLOW_THRESHOLD_FLAG, DEFAULT_GLOW_THRESHOLD));
    public static final float BLOOM_THRESHOLD_EF = clampThreshold(
            OrganelliumFlags.getFloat(BLOOM_THRESHOLD_FLAG, DEFAULT_BLOOM_THRESHOLD));

    private KawaseOptions() {
    }

    public static boolean glow() {
        return GLOW_ON;
    }

    public static boolean bloom() {
        return BLOOM_ON;
    }

    /** Gate unico: alguno de los dos efectos encendido => hay trabajo de post. */
    public static boolean active() {
        return GLOW_ON || BLOOM_ON;
    }

    public static float glowGain() {
        return GLOW_GAIN_EF;
    }

    public static float bloomGain() {
        return BLOOM_GAIN_EF;
    }

    public static float glowThreshold() {
        return GLOW_THRESHOLD_EF;
    }

    public static float bloomThreshold() {
        return BLOOM_THRESHOLD_EF;
    }

    /** true si el string es "true" (sin importar mayusculas ni espacios). */
    public static boolean parseFlag(String raw) {
        return "true".equalsIgnoreCase(raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT));
    }

    private static float parseFloat(String raw, float def) {
        if (raw == null) {
            return def;
        }
        try {
            return Float.parseFloat(raw.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /**
     * Ganancia acotada a [-64, 4].
     *
     * <p>[DELTA] S4-decies-quinquies (2026-11-21): el limite INFERIOR es negativo a proposito. Una
     * ganancia NEGATIVA es el INSTRUMENTO del atlas: el composite pinta el atlas del bloom ampliado
     * |ganancia|x y sin escena (ver `kawase_composite.fsh`), que es lo que separa "el bright pass no
     * deja pasar nada" de "deja pasar un valor pequeno". Es el mismo alfabeto que el `gain&lt;0` del
     * gather de la luz (`field_far.csh`). Con ganancia 0 el efecto es inerte, como siempre. (o_-)</p>
     */
    private static float clampGain(float v) {
        if (!(v >= -64.0f)) {
            return 0.0f;
        }
        return Math.min(v, 4.0f);
    }

    /** Umbral acotado a [0, 1] (la escena es LDR; un umbral >= 1 apaga el efecto). */
    private static float clampThreshold(float v) {
        if (!(v >= 0.0f)) {
            return 0.0f;
        }
        return Math.min(v, 1.0f);
    }
}
