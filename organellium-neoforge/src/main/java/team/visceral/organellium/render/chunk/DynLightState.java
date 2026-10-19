// [DELTA] Organellium (2026-10-19) - Module: neoforge
package team.visceral.organellium.render.chunk;

import team.visceral.organellium.Organellium;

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
 * mixin no toca nada => cero costo y vanilla exacto.</p>
 *
 * <p>[DELTA] L2-Vulkan: guarda el dato en DOS espacios, porque los consumidores no coinciden:
 * {@link #data()} en view space (lo que comparan los shaders del camino GL) y {@link #worldData()}
 * en mundo relativo a camara SIN rotar (el espacio de los fragmentos del backend Vulkan, que no
 * tiene ModelViewMat). Los dos salen del MISMO calculo, en el mismo frame.</p>
 *
 * <p>[DELTA] L2-Vulkan MULTI-FUENTE (2026-10-19): ademas del par de siempre, guarda las
 * {@link #MAX_SOURCES} fuentes mas cercanas como DOS bloques paralelos ({@link #sourcePos()} =
 * xyz + intensidad, {@link #sourceParams()} = radio + rgb) en MUNDO RELATIVO A CAMARA SIN ROTAR.
 * Las ranuras no usadas quedan en CERO => `w = 0` => INERTES: el shader las saltea por `break` y el
 * resultado es identico a vanilla. El camino GL sigue leyendo {@link #data()} (una sola fuente):
 * no se toca.</p>
 *
 * <p>Sin allocaciones: los arreglos son fijos y se reusan; el flag es volatile. (o^_^o)</p>
 */
public final class DynLightState {

    /**
     * [DELTA] L2-Vulkan multi-fuente: K = cuantas fuentes acumula el shader. El array del UBO
     * (`u_DynLightArray[8]` / `u_DynLightParamsArray[8]`) tiene EXACTAMENTE estas ranuras: si esto
     * cambia hay que cambiar el GLSL y el `@Uniform(count = MAX_SOURCES * 4)` del espejo Java.
     */
    public static final int MAX_SOURCES = 8;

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

    /**
     * [DELTA] L2-Vulkan multi-fuente: las K fuentes en MUNDO RELATIVO A CAMARA SIN ROTAR.
     * {@code SOURCE_POS[i*4 + 0..2] = xyz} y {@code [i*4 + 3] = intensidad} (0 = ranura inerte);
     * {@code SOURCE_PARAMS[i*4 + 0] = radio en bloques} y {@code [i*4 + 1..3] = color rgb}.
     */
    private static final float[] SOURCE_POS = new float[MAX_SOURCES * 4];
    private static final float[] SOURCE_PARAMS = new float[MAX_SOURCES * 4];

    private static int sourceCount;

    private static volatile boolean active;

    private DynLightState() {
    }

    /**
     * [DELTA] L2-Vulkan: el RADIO del aporte en bloques, leido de la opcion de JUGADOR
     * ({@code Organellium.options().quality.dynamicLightRadius}) y normalizado a la escalera
     * ({@link DynLightRadius}). Ya no es una constante: el jugador la mueve en el menu.
     */
    public static float radius() {
        return DynLightRadius.snap(Organellium.options().quality.dynamicLightRadius);
    }

    /**
     * [DELTA] C3 (2026-10-19): el mismo radio, en ENTERO. Existe porque el CAMPO DE IRRADIANCIA tiene
     * que usar EL MISMO alcance: es el mismo termino fisico (la luz de un emisor) y una antorcha
     * colocada y una en la mano tienen que llegar igual, o el jugador ve DOS luces distintas.
     */
    public static int radiusBlocks() {
        return (int) radius();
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

    /**
     * [DELTA] L2-Vulkan multi-fuente: publica las K fuentes del frame. `pos` y `params` vienen
     * empaquetados de a 4 floats por fuente (ver {@link #SOURCE_POS}); se copian `count` fuentes y
     * las ranuras restantes se ponen en CERO (inerte => vanilla exacto). Se llama SIEMPRE, tambien
     * con `count = 0`, para que no quede el frame anterior pegado.
     */
    public static void setSources(int count, float[] pos, float[] params) {
        int n = Math.max(0, Math.min(count, MAX_SOURCES));
        System.arraycopy(pos, 0, SOURCE_POS, 0, n * 4);
        System.arraycopy(params, 0, SOURCE_PARAMS, 0, n * 4);
        for (int i = n; i < MAX_SOURCES; i++) {
            int o = i * 4;
            SOURCE_POS[o] = 0.0f;
            SOURCE_POS[o + 1] = 0.0f;
            SOURCE_POS[o + 2] = 0.0f;
            SOURCE_POS[o + 3] = 0.0f;
            SOURCE_PARAMS[o] = 0.0f;
            SOURCE_PARAMS[o + 1] = 0.0f;
            SOURCE_PARAMS[o + 2] = 0.0f;
            SOURCE_PARAMS[o + 3] = 0.0f;
        }
        sourceCount = n;
    }

    /** [DELTA] L2-Vulkan: xyz + intensidad de las K fuentes (mundo relativo a camara). */
    public static float[] sourcePos() {
        return SOURCE_POS;
    }

    /** [DELTA] L2-Vulkan: radio + rgb de las K fuentes (mundo relativo a camara). */
    public static float[] sourceParams() {
        return SOURCE_PARAMS;
    }

    /** [DELTA] L2-Vulkan: cuantas ranuras de {@link #sourcePos()} son fuentes reales. */
    public static int sourceCount() {
        return sourceCount;
    }

    public static boolean isActive() {
        return active;
    }

    /** Solo valido si {@link #isActive()}. */
    public static float[] data() {
        return DATA;
    }
}
