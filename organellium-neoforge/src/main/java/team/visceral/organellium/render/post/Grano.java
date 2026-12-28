// [DELTA] GRANO (2026-12-19) - Module: neoforge
//
// EL GRANO: el dither de cuantizacion del present. Adicion grafica chica y propia de Organellium.
//
// POR QUE EXISTE: una imagen LDR (cielo, niebla, luz suave) se pinta en coma flotante y se guarda
// en 8 bits. Cuando el gradiente es lento, dos valores vecinos caen en el mismo byte durante
// decenas de pixeles => BANDAS DE COLOR visibles. El dither rompe esas bandas sumando un ruido
// de +-1/2 LSB ANTES de redondear a 8 bits: el ojo promedia y lee un gradiente continuo.
//
// DONDE VIVE Y POR QUE: es un pase de POST-PROCESO de pantalla completa, igual que la niebla o
// la cadena de AA, asi que vive en `render/post` al lado de SMAA. El pase corre al FINAL del
// present (despues del anti-aliasing, antes del swapchain) y lee la escena en 16F (ver `hdr()`)
// para que la precision no se haya perdido antes de que el grano llegue.
//
// QUE TOMA DE LA IDEA (no codigo, no marca): el ruido de gradiente entrelazado (IGN de Jimenez)
// se calcula por pixel; es barato (unos pocos FMA), no necesita textura ni VRAM y rompe las
// bandas sin dejar patron de rejilla. El patron es FIJO en pantalla: un dither animado titilaria.
//
// FLAGS (archivo del jugador o -D explicito; lo explicito manda):
//   organellium.grano          (bool, default true)  el pase y el target 16F
//   organellium.grano.fuerza   (float, default 1.0)  amplitud en LSB (1 = +-0.5/255; 0 = apagado)
//   organellium.grano.hdr      (bool, default true)  la escena se pinta en RGBA16F (si no, el
//                                                    grano solo actua en el ultimo blit)
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.post;

import net.vulkanmod.vulkan.util.MappedBuffer;
import team.visceral.organellium.glue.config.OrganelliumFlags;

/**
 * [DELTA] GRANO (2026-12-19) El dither de cuantizacion del present y sus perillas. (o_-)
 */
public final class Grano {

    /** El interruptor del pase (y de la escena en 16F). */
    public static final String CLAVE = "organellium.grano";

    /** La amplitud del ruido, en LSB (1,0 = +-0,5/255). 0 = apagado. */
    public static final String CLAVE_FUERZA = "organellium.grano.fuerza";

    /** El target de escena en RGBA16F (la presicion que el dither necesita para tener algo que romper). */
    public static final String CLAVE_HDR = "organellium.grano.hdr";

    private static final boolean ACTIVO = OrganelliumFlags.getBoolean(CLAVE, true);
    private static final float FUERZA = clampFuerza(OrganelliumFlags.getFloat(CLAVE_FUERZA, 1.0f));
    private static final boolean HDR = OrganelliumFlags.getBoolean(CLAVE_HDR, true);

    /** UBO del pase: x = 1/ancho, y = 1/alto, z = fuerza (0 = identidad), w = reservado. */
    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);

    private Grano() {
    }

    // ------------------------------------------------------------------ las perillas

    /**
     * El pase esta encendido? Con un shaderpack activo NO (el dueeno del present es el pack, igual
     * que con la niebla: dos duenos del mismo pixel es un conflicto de pipeline). El try/catch es
     * para los tests: `DefaultMainPass` es una clase de cliente y no debe cargarse en JUnit puro.
     * (o_-)
     */
    public static boolean activo() {
        if (!ACTIVO || FUERZA <= 0.0f) {
            return false;
        }
        try {
            return !net.vulkanmod.vulkan.pass.DefaultMainPass.postShaderActive();
        } catch (Throwable t) {
            return true;
        }
    }

    /** La escena se pinta en RGBA16F? Solo cuando el pase esta encendido. (^o^) */
    public static boolean hdr() {
        return HDR && activo();
    }

    /** La amplitud configurada, en LSB. (o_-) */
    public static float fuerza() {
        return FUERZA;
    }

    /** El UBO del pase (registrado por nombre en `Uniforms.vec4f_uniformMap`). (o_-) */
    public static MappedBuffer uniform() {
        return PARAMS;
    }

    /** Escribe el tamano de la escena y la fuerza en el UBO del pase. (o_-) */
    public static void fijarUniforms(int ancho, int alto) {
        PARAMS.putFloat(0, 1.0f / Math.max(1, ancho));
        PARAMS.putFloat(4, 1.0f / Math.max(1, alto));
        PARAMS.putFloat(8, FUERZA);
        PARAMS.putFloat(12, 0.0f);
    }

    private static float clampFuerza(float v) {
        if (Float.isNaN(v) || v <= 0.0f) {
            return 0.0f;
        }
        return Math.min(2.0f, v);
    }

    // ------------------------------------------------------------------ la forma (espejo del shader)

    /**
     * [DELTA] GRANO (2026-12-19) EL RUIDO DE GRADIENTE ENTRELAZADO (IGN) del pixel (x, y) en [0,1).
     *
     * <p>Es la MISMA formula que `organelliumGrano` en `grano.fsh`: dos formulas = dos sitios donde
     * equivocarse. El `fract` se escribe como `v - floor(v)` (GLSL y Java redondean igual hacia abajo
     * con `floor`). (o_-)</p>
     */
    public static float ruido(int x, int y) {
        float f = 0.06711056f * (float) x + 0.00583715f * (float) y;
        float g = f - (float) Math.floor(f);
        float h = 52.9829189f * g;
        return h - (float) Math.floor(h);
    }

    /**
     * [DELTA] GRANO (2026-12-19) El color tras el dither (en [0,1]), antes de cuantizar a 8 bits.
     *
     * <p>Amplitud `fuerza` LSB = `fuerza / 255`; el centro es 0,5 para que la media NO cambie (el
     * dither agrega varianza, nunca sesgo). (o_-)</p>
     */
    public static float dither(float v, int x, int y, float fuerza) {
        float d = v + (ruido(x, y) - 0.5f) * (fuerza / 255.0f);
        return d < 0.0f ? 0.0f : (d > 1.0f ? 1.0f : d);
    }

    /** El byte que queda al cuantizar el dither (redondeo al mas cercano). Es lo que mide el gate. (o_-) */
    public static int byte8(float v, int x, int y, float fuerza) {
        return Math.round(dither(v, x, y, fuerza) * 255.0f);
    }
}
