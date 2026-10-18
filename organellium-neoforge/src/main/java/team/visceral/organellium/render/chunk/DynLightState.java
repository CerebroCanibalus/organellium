// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.chunk;

/**
 * [DELTA] L2c: estado de la luz dinamica COMPARTIDO entre dos caminos que no se hablan:
 *
 * <ul>
 *   <li>el <b>terreno</b>, que usa NUESTRO shader y recibe los uniformes por
 *       {@code ChunkShaderInterface} (no pasa por aca);</li>
 *   <li>los shaders de <b>vanilla</b> que overrideamos (entidad, sombra, particula), que se alimentan
 *       desde un mixin en {@code ShaderInstance#apply} y por eso necesitan los datos en un lugar
 *       accesible sin depender del renderer de chunks.</li>
 * </ul>
 *
 * <p>Se llena UNA vez por frame en {@code DefaultChunkRenderer} (que ya calcula la fuente para el
 * terreno) y el mixin solo lo lee. Sin fuente activa queda apagado y el mixin no toca nada ⇒ cero
 * costo y vanilla exacto.</p>
 *
 * <p>Sin allocaciones: el arreglo es fijo y se reusa; el flag es volatile. (o^_^o)</p>
 */
public final class DynLightState {

    /** Radio del aporte en bloques (mismo que el terreno). */
    public static final float RADIUS = 8.0f;

    /** {x, y, z, intensidad, r, g, b} en ESPACIO DE VISTA. */
    private static final float[] DATA = new float[7];

    private static volatile boolean active;

    private DynLightState() {
    }

    /** La llama el renderer de chunks una vez por frame. Intensidad 0 = apagado. */
    public static void set(float x, float y, float z, float intensity, float r, float g, float b) {
        if (intensity <= 0.0f) {
            active = false;
            return;
        }
        DATA[0] = x;
        DATA[1] = y;
        DATA[2] = z;
        DATA[3] = intensity;
        DATA[4] = r;
        DATA[5] = g;
        DATA[6] = b;
        active = true;
    }

    public static boolean isActive() {
        return active;
    }

    /** Solo valido si {@link #isActive()}. */
    public static float[] data() {
        return DATA;
    }
}
