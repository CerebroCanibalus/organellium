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
 * <p>Se llena UNA vez por frame en {@link DynLightSource} (el calculo unico, que corren los dos
 * backends: el GL desde {@code DefaultChunkRenderer.setupSunUniforms} y el VULKAN desde
 * {@code VulkanDynLightFeed}) y los consumidores solo lo leen. Sin fuente activa queda apagado y el
 * mixin no toca nada ⇒ cero costo y vanilla exacto.</p>
 *
 * <p>[DELTA] L2-Vulkan: guarda el dato en DOS espacios, porque los consumidores no coinciden:
 * {@link #data()} en view space (lo que comparan los shaders del camino GL) y {@link #worldData()}
 * en mundo relativo a camara SIN rotar (el espacio de los fragmentos del backend Vulkan, que no
 * tiene ModelViewMat). Los dos salen del MISMO calculo, en el mismo frame.</p>
 *
 * <p>Sin allocaciones: el arreglo es fijo y se reusa; el flag es volatile. (o^_^o)</p>
 */
public final class DynLightState {

    /** Radio del aporte en bloques (mismo que el terreno). */
    public static final float RADIUS = 8.0f;

    /** {x, y, z, intensidad, r, g, b} en ESPACIO DE VISTA (lo que comparan los shaders del camino GL). */
    private static final float[] DATA = new float[7];

    /**
     * [DELTA] L2-Vulkan (2026-10-19): la MISMA fuente (mismo frame, mismo calculo) en MUNDO
     * relativo a la CAMARA y <b>sin rotar</b> ({x, y, z}). Es el espacio de los fragmentos del
     * backend VULKAN: ahi el vertex shader arma la posicion con el push constant
     * {@code ChunkOffset = origen del area - camara} (`DrawBuffers.updateChunkAreaOrigin`) y NO hay
     * ModelViewMat, asi que `worldPos`/`v_FragViewPos` es mundo relativo a camara, sin rotar.
     * Rotar (mulDirection) rompe la distancia contra ese fragmento. El camino GL sigue usando
     * {@link #data()} (view space).
     */
    private static final float[] WORLD = new float[3];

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

    /** [DELTA] L2-Vulkan: la misma fuente en mundo relativo a camara, sin rotar. Ver {@link #WORLD}. */
    public static void setWorld(float x, float y, float z) {
        WORLD[0] = x;
        WORLD[1] = y;
        WORLD[2] = z;
    }

    /** [DELTA] L2-Vulkan: solo valido si {@link #isActive()}; lo consume el UBO de Vulkan. */
    public static float[] worldData() {
        return WORLD;
    }

    public static boolean isActive() {
        return active;
    }

    /** Solo valido si {@link #isActive()}. */
    public static float[] data() {
        return DATA;
    }
}
