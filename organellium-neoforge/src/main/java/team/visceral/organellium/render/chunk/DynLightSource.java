// [DELTA] L2-Vulkan: luz dinamica/coloreada - LA FUENTE UNICA del calculo (backend-agnostica).
package team.visceral.organellium.render.chunk;

import net.minecraft.client.Minecraft;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import org.joml.Matrix4fc;
import org.joml.Vector3f;

/**
 * [DELTA] L2-Vulkan (2026-10-19): el calculo de la luz dinamica, en UN SOLO lugar.
 *
 * <p><b>Por que se extrajo</b>: hasta hoy el calculo vivia dentro de
 * {@code DefaultChunkRenderer.setupSunUniforms}, que es el renderer de chunks del camino <b>OpenGL</b>
 * (Embeddium). El backend <b>Vulkan</b> (canonico) NO pasa por ahi: dibuja el terreno con
 * {@code net.vulkanmod.render.chunk.WorldRenderer} y ademas el {@code MixinPlugin} apaga los mixins
 * del camino GL con {@code organellium.render.backend=vulkan} ⇒ {@code DynLightState} quedaba
 * <b>vacio para siempre</b> y cualquier uniform que lo leyera habria escrito ceros en silencio.
 * Dos copias del calculo serian dos fuentes de verdad ⇒ este archivo es la unica.</p>
 *
 * <p><b>Contrato de salida</b>: el arreglo devuelto es {@code {x, y, z, intensidad, r, g, b}} con la
 * posicion en <b>ESPACIO DE VISTA</b> (rotada: es contra lo que la comparan los shaders del camino GL)
 * e intensidad {@code 0} = INERTE (look exactamente vanilla). Ademas publica en {@link DynLightState}
 * las DOS formas del mismo dato: la rotada ({@code data()}, camino GL) y la de <b>mundo relativo a
 * camara sin rotar</b> ({@code worldData()}, la que consumen los fragment shaders del backend VULKAN,
 * que no tienen ModelViewMat).</p>
 *
 * <p><b>Flags</b> (los mismos de siempre, ya reenviados en {@code build.gradle.kts}):
 * {@code organellium.render.dynamicLight} (default OFF: es un cambio de look) y
 * {@code organellium.render.dynamicLight.gain} (perilla de brillo sin recompilar). (o^_^o)</p>
 */
public final class DynLightSource {

    /** Resultado reusado: 7 floats, sin allocaciones por frame. Indices = {x,y,z,int,r,g,b}. */
    private static final float[] OUT = new float[7];

    /** Scratch de la direccion camara->fuente antes de rotarla a espacio de vista. */
    private static final Vector3f SCRATCH = new Vector3f();

    /** Flag de la luz dinamica. Default OFF (es un cambio de look). */
    private static final boolean ENABLED =
            Boolean.getBoolean("organellium.render.dynamicLight");

    /**
     * [DELTA] L2b: GANANCIA de la luz dinamica. Es la unica perilla de brillo y se lee de una
     * propiedad para poder ajustarla SIN recompilar (la iteracion visual cuesta una corrida entera
     * por captura, asi que la perilla tiene que estar fuera del build).
     */
    private static final float GAIN =
            Float.parseFloat(System.getProperty("organellium.render.dynamicLight.gain", "0.45"));

    private DynLightSource() {
    }

    /**
     * Calcula la fuente de este frame y la publica en {@link DynLightState}. Devuelve el MISMO
     * arreglo reusado (nunca {@code null}; con el flag OFF o sin fuente queda en ceros).
     *
     * @param modelView matriz model-view del frame (se usa SOLO su rotacion: {@code mulDirection}).
     */
    public static float[] update(Matrix4fc modelView) {
        float dynIntensity = 0.0f;
        float dynX = 0.0f;
        float dynY = 0.0f;
        float dynZ = 0.0f;
        float[] dynColor = EmitterColor.WHITE;
        if (ENABLED) {
            Minecraft mc = Minecraft.getInstance();
            if (mc.player != null) {
                // [DELTA] L2: el color sale de PROMEDIAR la textura del bloque que se tiene en la mano
                // (EmitterColor) => cualquier bloque de cualquier mod emite SU color, sin tablas.
                BlockState held = heldBlockState(mc.player);
                int emit = held == null ? 0 : held.getLightEmission();
                // [DELTA] L2d: ORIGEN de la fuente. Por defecto el pecho del jugador (item en la mano);
                // si la fuente resulta ser un bloque COLOCADO, se reemplaza por el CENTRO de ese bloque
                // -- la luz tiene que salir de donde esta la fogata, no de donde esta el jugador.
                double srcX = mc.player.getX();
                double srcY = mc.player.getY() + 0.9;
                double srcZ = mc.player.getZ();
                if (emit <= 0 && mc.level != null) {
                    // La mano no emite => el emisor COLOCADO mas cercano (fogata, linterna de mar,
                    // glowstone en el suelo). Escaneo acotado, re-hecho SOLO al cambiar de bloque.
                    net.minecraft.core.BlockPos src = WorldLightSource.nearest(mc.level, mc.player);
                    if (src != null) {
                        held = mc.level.getBlockState(src);
                        emit = held.getLightEmission();
                        srcX = src.getX() + 0.5;
                        srcY = src.getY() + 0.5;
                        srcZ = src.getZ() + 0.5;
                    }
                }
                if (emit > 0) {
                    var cam = mc.gameRenderer.getMainCamera().getPosition();
                    // [DELTA] L2-Vulkan: el vector CAMARA -> fuente SIN rotar es el que consume el
                    // UBO del backend Vulkan (sus fragmentos estan en mundo relativo a camara, sin
                    // rotar: `worldPos`/`v_FragViewPos`) => se publica ANTES de rotarlo. El camino
                    // GL sigue leyendo la forma rotada (view space) de DynLightState.data().
                    DynLightState.setWorld((float) (srcX - cam.x),
                            (float) (srcY - cam.y),
                            (float) (srcZ - cam.z));
                    // Vector CAMARA -> fuente, transformado por la rotacion de la vista
                    // (`mulDirection` ignora la traslacion: exactamente lo que se quiere aca).
                    SCRATCH.set(srcX - cam.x,
                            srcY - cam.y,
                            srcZ - cam.z).mulDirection(modelView);
                    dynX = SCRATCH.x;
                    dynY = SCRATCH.y;
                    dynZ = SCRATCH.z;
                    dynIntensity = (emit / 15.0f) * GAIN;
                    dynColor = EmitterColor.of(held);
                }
            }
        }

        OUT[0] = dynX;
        OUT[1] = dynY;
        OUT[2] = dynZ;
        OUT[3] = dynIntensity;
        OUT[4] = dynColor[0];
        OUT[5] = dynColor[1];
        OUT[6] = dynColor[2];
        // [DELTA] L2c: el MISMO dato va al estado compartido, que alimenta los shaders de VANILLA
        // (entidad, sombra, particula) desde el mixin de `ShaderInstance#apply` y ahora tambien el
        // UBO de Vulkan (DynLightUniforms). Una sola fuente para los dos backends.
        DynLightState.set(OUT[0], OUT[1], OUT[2], OUT[3], OUT[4], OUT[5], OUT[6]);
        return OUT;
    }

    /**
     * [DELTA] L4/L2: el {@code BlockState} de lo que el jugador tiene en la mano, o {@code null}.
     * Generico a proposito: de aca salen TANTO la emision (brillo) como el color promedio de la
     * textura, asi que un bloque de un mod funciona sin ninguna lista hardcodeada.
     */
    private static BlockState heldBlockState(Player player) {
        BlockState best = null;
        int bestEmit = 0;
        for (ItemStack stack : new ItemStack[] { player.getMainHandItem(), player.getOffhandItem() }) {
            if (stack.getItem() instanceof net.minecraft.world.item.BlockItem blockItem) {
                BlockState state = blockItem.getBlock().defaultBlockState();
                int emit = state.getLightEmission();
                if (emit > bestEmit) {
                    bestEmit = emit;
                    best = state;
                }
            }
        }
        return best;
    }
}
