// [DELTA] S4-decies-septies (2026-11-22) - Module: neoforge
package team.visceral.organellium.render.lighting;

import net.vulkanmod.vulkan.util.MappedBuffer;
import net.vulkanmod.vulkan.shader.Uniforms;

/**
 * [DELTA] S4-decies-septies (2026-11-22) El UBO del pase aditivo del bloom.
 *
 * <p><b>POR QUE EN SU PROPIA CLASE</b>: el valor lo consulta el uploader del vendor por NOMBRE de
 * campo GLSL ({@code BloomParams}) a traves de {@code Uniforms.vec4f_uniformMap}, que resuelve a un
 * {@code Supplier<MappedBuffer>}. Igual que {@code KawaseUniforms} o {@code DepthEdgeUniforms}:
 * para que lo resuelva tiene que estar en ese mapa. (^o^)</p>
 *
 * <p><b>POR QUE SE REGISTRA DESDE AQUI Y NO EN {@code Uniforms.java}</b>: ese fichero es del track
 * RENDER. El mapa es {@code public static}, asi que se puede poblar sin tocarlo; el coste es que
 * hay que volver a registrarlo si el vendor reconstruye el mapa (reload de recursos), y por eso
 * {@link #registrar()} es idempotente y se llama en CADA construccion del pipeline. (o_-)</p>
 *
 * <p><b>EL NUMERO ES UNO SOLO</b>: la ganancia se aplica AQUI y en ningun otro sitio (landmine 146:
 * dos escalas que se multiplican y el numero deja de ser el elegido). El splat escribe energia
 * cruda. (o_O)</p>
 */
public final class OrganelliumBloomUniforms {

    /** x = ganancia, y = modo, z/w reservados. Un vec4: el std140 no deja relleno oculto. */
    private static final MappedBuffer PARAMS = new MappedBuffer(4 * Float.BYTES);

    private OrganelliumBloomUniforms() {
    }

    public static MappedBuffer params() {
        return PARAMS;
    }

    /** Idempotente: si el vendor reconstruye el mapa, se vuelve a poner. */
    public static void registrar() {
        Uniforms.vec4f_uniformMap.put("BloomParams", OrganelliumBloomUniforms::params);
    }

    public static void actualizar(float ganancia, int modo) {
        PARAMS.putFloat(0, ganancia);
        PARAMS.putFloat(4, (float) modo);
        PARAMS.putFloat(8, 0.0f);
        PARAMS.putFloat(12, 0.0f);
    }
}
