// [DELTA] L2-Vulkan (2026-10-19): UBO de la luz dinamica/coloreada para el backend VULKAN.
//
// DOS vec4 + DOS arrays de vec4 std140, registrados en `Uniforms.setupDefaultUniforms()` como
// "u_DynLight", "u_DynLightParams", "u_DynLightArray" y "u_DynLightParamsArray". Van AL FINAL del
// bloque `layout(binding = 1) uniform UBO { ... }` del fragment shader (stage FRAGMENT) del terreno
// (y de la familia entera de entidades/particulas/sombra), con este layout FIJO (contrato):
//
//   u_DynLight              xyz = fuente PRIMARIA en MUNDO RELATIVO A CAMARA y SIN ROTAR, w = intensidad (0 = inerte)
//   u_DynLightParams        x   = radio en bloques, yzw = color rgb de la fuente primaria
//   u_DynLightArray[8]      xyz = fuente i, w = intensidad de la fuente i (0 = ranura INERTE)
//   u_DynLightParamsArray[8] x  = radio en bloques, yzw = color rgb de la fuente i
//
// MULTI-FUENTE (2026-10-19): el shader ACUMULA las K = 8 fuentes mas cercanas en vez de competir por
// una sola (con 2+ luces el emisor SALTABA de una a otra: parpadeo / apagado). Las ranuras no usadas
// van en CERO => `w = 0` => el shader las saltea por `break` => resultado identico a vanilla.
//
// ESPACIO (ojo, no es "view space"): el GLSL compara contra `worldPos`/`v_FragViewPos`, y en el
// backend Vulkan esos fragmentos son mundo relativo a camara SIN rotar (el vertex arma la posicion
// con el push constant `ChunkOffset = origen del area - camara`: DrawBuffers.updateChunkAreaOrigin)
// porque el UBO del vertex NO tiene ModelViewMat. Rotar el vector (view space, como si necesita el
// camino GL) haria que la distancia al fragmento salga mal salvo mirando al norte.
//
// std140: cada vec4 ocupa 16 bytes alineados a 16 => despues de `vec3 FogSunDir` (12 bytes en su
// ranura de 16) el par cae en los offsets 64/80 y los arrays en 96..224 y 224..352 (bloque de 352
// bytes). El orden y el tamano del lado Java NO son cosmeticos: `AlignedStruct.Builder` calcula
// offsets y el `range` del descriptor desde la lista de campos, y `PipelineFactory` la arma por
// REFLEXION de la clase anidada @Ubo => el struct Java y el bloque GLSL tienen que ser el MISMO
// layout. El array se declara como `float[]` con `@Uniform(count = 32)`: el builder lo trata como un
// bloque `float_array` (align 4 floats = 16 B, size 32 floats = 128 B), que es EXACTAMENTE
// `vec4 nombre[8]` std140.
//
// El valor NO se arma aca: se lee de `DynLightState` (estado compartido, backend-agnostico) que llena
// `DynLightSource` una vez por frame. Clase separada del calculo por el mismo motivo que
// `DepthEdgeUniforms` esta separado de `DepthEdgeAA`: aca se aloca MappedBuffer (LWJGL) y el calculo
// puro no debe cargarla. (o^_^o)
package net.vulkanmod.render.lighting;

import net.vulkanmod.vulkan.util.MappedBuffer;
import team.visceral.organellium.render.chunk.DynLightState;

public final class DynLightUniforms {

    /** K = 8 fuentes x 4 floats = 32 floats por array (128 bytes). */
    private static final int ARRAY_FLOATS = DynLightState.MAX_SOURCES * 4;

    private static final MappedBuffer DYN_LIGHT = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer DYN_LIGHT_PARAMS = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer DYN_LIGHT_ARRAY = new MappedBuffer(ARRAY_FLOATS * Float.BYTES);
    private static final MappedBuffer DYN_LIGHT_PARAMS_ARRAY = new MappedBuffer(ARRAY_FLOATS * Float.BYTES);

    private DynLightUniforms() {
    }

    /** Primer vec4 del par (fuente PRIMARIA, mundo relativo a camara sin rotar + intensidad). */
    public static MappedBuffer dynLight() {
        return DYN_LIGHT;
    }

    /** Segundo vec4 del par (radio en bloques + color rgb de la primaria). */
    public static MappedBuffer dynLightParams() {
        return DYN_LIGHT_PARAMS;
    }

    /** [DELTA] L2-Vulkan multi-fuente: xyz + intensidad de las K fuentes (`u_DynLightArray[8]`). */
    public static MappedBuffer dynLightArray() {
        return DYN_LIGHT_ARRAY;
    }

    /** [DELTA] L2-Vulkan multi-fuente: radio + rgb de las K fuentes (`u_DynLightParamsArray[8]`). */
    public static MappedBuffer dynLightParamsArray() {
        return DYN_LIGHT_PARAMS_ARRAY;
    }

    /**
     * Escribe el par y los DOS arrays de uniforms del frame. La llama el feed por frame del backend
     * Vulkan (`team.visceral.organellium.render.lighting.VulkanDynLightFeed`) DESPUES de
     * `DynLightSource.update()`.
     *
     * <p>Con la fuente apagada (o sin fuente en la mano) se escriben CEROS explicitos en el par: no
     * alcanza con confiar en `DynLightState.data()`, porque `set(..., intensidad 0, ...)` deja el
     * arreglo con los valores del frame anterior a proposito (apaga el flag y no lo toca). w = 0 es el
     * kill-switch del termino en el shader => look vanilla exacto. Los arrays ya vienen en cero desde
     * `DynLightState.setSources(0, ...)`.</p>
     */
    public static void update() {
        boolean on = DynLightState.isActive();
        float[] d = DynLightState.data();
        // [DELTA] L2-Vulkan: la POSICION sale de `worldData()` (mundo relativo a camara, SIN rotar),
        // NO de `data()`: el GLSL compara contra `worldPos`/`v_FragViewPos`, que en el backend Vulkan
        // es mundo relativo a camara (el vertex arma la posicion con el push constant
        // `ChunkOffset = origen del area - camara`, DrawBuffers.updateChunkAreaOrigin) y NO hay
        // ModelViewMat. Con la forma rotada (view space) la distancia sale mal salvo mirando al norte.
        // Intensidad y color son iguales en los dos espacios.
        float[] w = DynLightState.worldData();

        DYN_LIGHT.putFloat(0, on ? w[0] : 0.0f);
        DYN_LIGHT.putFloat(4, on ? w[1] : 0.0f);
        DYN_LIGHT.putFloat(8, on ? w[2] : 0.0f);
        DYN_LIGHT.putFloat(12, on ? d[3] : 0.0f);

        DYN_LIGHT_PARAMS.putFloat(0, DynLightState.radius());
        DYN_LIGHT_PARAMS.putFloat(4, on ? d[4] : 0.0f);
        DYN_LIGHT_PARAMS.putFloat(8, on ? d[5] : 0.0f);
        DYN_LIGHT_PARAMS.putFloat(12, on ? d[6] : 0.0f);

        // [DELTA] L2-Vulkan multi-fuente: los DOS arrays paralelos. Las ranuras no usadas ya estan en
        // cero (DynLightState.setSources) => w = 0 => el shader las saltea. `putFloat` recibe un
        // OFFSET EN BYTES, por eso el *4.
        float[] pos = DynLightState.sourcePos();
        float[] params = DynLightState.sourceParams();
        for (int i = 0; i < ARRAY_FLOATS; i++) {
            DYN_LIGHT_ARRAY.putFloat(i * 4, pos[i]);
            DYN_LIGHT_PARAMS_ARRAY.putFloat(i * 4, params[i]);
        }
    }
}
