// [DELTA] P2 (2026-10-20): LAS FUENTES DINAMICAS PARA EL SPLAT DEL CAMPO.
// Ver docs/plans/luz-diseno-final-2026-10-20.md (P2: la luz dinamica entra al MISMO volumen que la
// del mundo, y el DDA por pixel desaparece).
package team.visceral.organellium.render.lighting;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

import net.vulkanmod.vulkan.memory.MemoryTypes;
import net.vulkanmod.vulkan.memory.StorageBuffer;
import org.lwjgl.vulkan.VkCommandBuffer;
import team.visceral.organellium.render.chunk.DynLightSource;
import team.visceral.organellium.render.chunk.DynLightState;

/**
 * Las fuentes de luz DINAMICA de este frame, en el formato que lee el splat
 * ({@code basic/field_splat/field_splat.csh}).
 *
 * <p><b>Por que un SSBO y no un uniform</b>: las posiciones son coordenadas de MUNDO y un float no las
 * aguanta (a 30 millones de bloques, un float tiene precision de 2 bloques => la luz saltaria). Van
 * como enteros. El uniform tiene el problema de que el bloque del UBO tiene que coincidir con el
 * espejo Java EXACTAMENTE, y un array de fuentes en un UBO es mas fragil que un SSBO propio.
 *
 * <p><b>El formato</b> (8 uints por fuente, el shader lee `dyn[base + 0..7]`):
 * <ul>
 *   <li>[0..2] = la posicion en bloques de MUNDO (enteros)</li>
 *   <li>[3] = nivel (0..15) | factor de intensidad (0..255) &lt;&lt; 8</li>
 *   <li>[4] = color rgb (8 bits por canal)</li>
 *   <li>[5..7] = relleno</li>
 * </ul>
 *
 * <p><b>El nivel</b> sale de la intensidad: la intensidad de la fuente dinamica es
 * {@code (emision/15) * GAIN}, asi que el nivel de vanilla (la emision del bloque) se recupera como
 * {@code intensidad * 15 / GAIN}. Con eso el alcance de la luz de la mano es el de una antorcha
 * (14 bloques) y no el del radio del jugador.
 */
public final class DynLightSplatSources {

    /**
     * [DELTA] LUMINA 2.0 P10 (2026-11-18): **CUANTAS FUENTES CABEN EN EL SPLAT (64), INDEPENDIENTE
     * DEL UBO DEL FRAGMENT.**
     *
     * <p>Antes era `DynLightState.MAX_SOURCES` (8) porque las dos cosas eran la misma lista. Al
     * separarlas se puede subir el VOLUMEN (el terreno, que son todos los pixeles) sin tocar el UBO
     * del fragment, que tiene el array `vec4 u_DynLightArray[8]` declarado en <b>16 shaders</b> y un
     * layout std140 que hay que cambiar en bloque (y ahi el bucle es POR PIXEL, con un DDA por
     * fuente: 64 seria 8x el coste de cada entidad).</p>
     *
     * <p>El limite del fragment queda declarado: las ENTIDADES ven las 8 mas puntuadas; el TERRENO ve
     * las 64. {@code organellium.light.splat.max} (default 64) es el brazo de A/B y
     * {@code =8} devuelve el comportamiento de antes al byte.</p>
     */
    // [DELTA] (2026-11-19, T3-z) **EL FLAG SE LEE CON EL LECTOR CANONICO, NO CON `Integer.getInteger`.**
    //
    // POR QUE: la puerta G11 es un A/B de `splat.max` (8 contra 64) y la unica via de pasar un flag
    // fuera de la lista blanca del `.kts` es el ARCHIVO del motor (`-ExtraCfg` del arnes). Un
    // `Integer.getInteger` solo ve system properties: el brazo `=8` se habria quedado en 64 y el A/B
    // habria medido DOS VECES EL MISMO CAMINO (la landmine 72, en su version de entero). El lector
    // canonico mira primero la propiedad y despues el archivo. (x_x)
    public static final int MAX = Math.max(1, Math.min(64,
            team.visceral.organellium.glue.config.OrganelliumFlags.getInt(
                    "organellium.light.splat.max", 64)));

    /** 8 uints por fuente (el shader los lee con el mismo stride). */
    public static final int UINTS_PER_SOURCE = 8;

    public static final int BYTES = MAX * UINTS_PER_SOURCE * Integer.BYTES;

    /** [DELTA] (2026-11-19): el valor EFECTIVO, una vez, en el log (landmine 131). (o_-) */
    private static boolean traceOnce;

    static void traceOnce() {
        if (traceOnce) {
            return;
        }
        traceOnce = true;
        net.vulkanmod.Initializer.LOGGER.info("[DynLight] splat.max={} ({} B de buffer; el UBO del "
                + "fragment sigue en 8)", MAX, BYTES);
    }

    private static StorageBuffer buffer;

    private static final ByteBuffer STAGING =
            ByteBuffer.allocateDirect(BYTES).order(ByteOrder.LITTLE_ENDIAN);
    private static final IntBuffer STAGING_I = STAGING.asIntBuffer();

    /**
     * [DELTA] (2026-11-14) LA FIRMA DE LO ULTIMO SUBIDO: si no cambia, la luz dinamica no cambio y el
     * composito puede dormir (ver `OrganelliumField.tick`). Se calcula en {@link #upload} sobre los
     * `n` uints que de verdad se suben (8 por fuente), asi que cuesta 64 multiplicaciones por frame.
     */
    private static int firma;

    private DynLightSplatSources() {
    }

    /** La firma de la lista subida en el ultimo {@link #upload}. (o_-) */
    public static int firma() {
        return firma;
    }

    public static StorageBuffer buffer() {
        if (buffer == null) {
            buffer = new StorageBuffer(BYTES, MemoryTypes.HOST_MEM);
        }
        return buffer;
    }

    /**
     * [DELTA] (2026-12-16) La fuente `i` tal como se subio: posicion de MUNDO y nivel de vanilla.
     *
     * <p>Lo usa la mascara del splat para marcar solo las secciones al alcance cuando una fuente se
     * MUEVE (antes se marcaban las ocho mil). Devuelve false si la ranura esta inerte o fuera del
     * conteo de este frame (el staging conserva valores viejos mas alla de `n`). (o_-)</p>
     */
    public static boolean fuente(int i, int n, int[] out) {
        if (i < 0 || i >= n || i >= MAX) {
            return false;
        }
        int base = i * UINTS_PER_SOURCE;
        int level = STAGING_I.get(base + 3) & 255;
        int factor = (STAGING_I.get(base + 3) >>> 8) & 255;
        if (level <= 0 || factor <= 0) {
            return false;
        }
        out[0] = STAGING_I.get(base);
        out[1] = STAGING_I.get(base + 1);
        out[2] = STAGING_I.get(base + 2);
        out[3] = level;
        return true;
    }

    /**
     * Llena el staging con las fuentes de este frame (convertidas a MUNDO) y lo sube a la GPU.
     *
     * @param camX la posicion de la camara en el mundo: las fuentes llegan RELATIVAS a la camara
     *             (`DynLightState.sourcePos`), y el campo trabaja en mundo.
     */
    public static void upload(VkCommandBuffer cb, double camX, double camY, double camZ) {
        STAGING_I.clear();
        // [DELTA] P10: la lista del SPLAT (hasta 64) sale de `DynLightSource`, no del UBO del
        // fragment (que se queda en 8 a proposito: ver `MAX`).
        traceOnce();
    int n = Math.min(team.visceral.organellium.render.chunk.DynLightSource.splatCount(), MAX);
        float[] pos = team.visceral.organellium.render.chunk.DynLightSource.splatPos();
        float[] par = team.visceral.organellium.render.chunk.DynLightSource.splatParams();
        for (int i = 0; i < n; i++) {
            int o = i * 4;
            float inten = pos[o + 3];
            if (inten <= 0.0f) {
                continue;
            }
            // El nivel de vanilla de la fuente (la emision del bloque que lleva): la intensidad es
            // `(emision/15) * GAIN`, asi que se deshace la ganancia.
            int level = Math.round(inten * 15.0f / DynLightSource.GAIN);
            if (level <= 0) {
                continue;
            }
            level = Math.min(15, level);
            // [DELTA] (2026-11-14) LA GANANCIA SE DESHACE UNA VEZ, NO DOS.
            //
            // EL BUG (reportado: "la luz dinamica se ve mucho menos potente"): el `factor` era
            // `inten * 255`, y `inten` YA lleva la ganancia dentro (`(emision/15) * GAIN`). O sea,
            // la ganancia se aplicaba DOS veces: una en el nivel (que se deshacia dividiendo) y
            // otra aqui (que no) => una antorcha en la mano valia 0,45 de una colocado. MEDIDO en
            // el log: `intensidad=0.42` => factor 107 (42 %) cuando el nivel ya era 14, el de una
            // antorcha COLOCADA (que en el campo horneado vale 255 en su bloque).
            //
            // AHORA: `inten / GAIN` = la emision real sobre 15 => 238 para una antorcha (93 %). Lo
            // que quede por debajo de 255 es la parte que NO es emision pura (un mob ardiendo se
            // pide con un factor deliberado, ver `DynLightSource`). (o_-)
            int factor = Math.round(inten / DynLightSource.GAIN * 255.0f);
            if (factor <= 0) {
                continue;
            }
            factor = Math.min(255, factor);
            int wx = (int) Math.floor(pos[o] + camX);
            int wy = (int) Math.floor(pos[o + 1] + camY);
            int wz = (int) Math.floor(pos[o + 2] + camZ);
            int r = clamp255(Math.round(par[o + 1] * 255.0f));
            int g = clamp255(Math.round(par[o + 2] * 255.0f));
            int b = clamp255(Math.round(par[o + 3] * 255.0f));
            int base = i * UINTS_PER_SOURCE;
            STAGING_I.put(base, wx);
            STAGING_I.put(base + 1, wy);
            STAGING_I.put(base + 2, wz);
            STAGING_I.put(base + 3, level | (factor << 8));
            STAGING_I.put(base + 4, r | (g << 8) | (b << 16));
            // [DELTA] (2026-11-14) EL RESTO SUB-BLOQUE DE LA POSICION (1/16 de bloque, -8..+7).
            //
            // POR QUE: el shader medía la distancia de centro de bloque a centro de bloque, así que la
            // fuente y SU SOMBRA quedaban corridas hasta medio bloque respecto de donde se ve. Con el
            // resto, el splat mide desde el punto REAL: `pos16 = bloque*16 + 8 + resto`. Con resto 0
            // (la fuente en el centro del bloque) la cuenta es idéntica a la de antes. (o_-)
            STAGING_I.put(base + 5, resto16(pos[o] + camX, wx));
            STAGING_I.put(base + 6, resto16(pos[o + 1] + camY, wy));
            STAGING_I.put(base + 7, resto16(pos[o + 2] + camZ, wz));
        }
        STAGING.position(0).limit(BYTES);
        buffer().reset();
        buffer().recordCopyCmd(STAGING);
        // [DELTA] (2026-11-14) la firma, para que el composito sepa si ESTO cambio.
        int h = 17;
        int uints = Math.min(n, MAX) * UINTS_PER_SOURCE;
        for (int i = 0; i < uints; i++) {
            h = h * 31 + STAGING_I.get(i);
        }
        firma = h;
    }

    private static int clamp255(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    /**
     * El resto de la posicion dentro del bloque, en 1/16 de bloque y en -8..+7 (0 = el CENTRO del
     * bloque, que es lo que asumia el shader antes de este cambio). ESPEJO: `field_splat.csh`
     * (`pos16 = ep*16 + 8 + resto`). (o_-)
     */
    private static int resto16(double v, int bloque) {
        return (int) Math.round(v * 16.0) - (bloque * 16 + 8);
    }
}
