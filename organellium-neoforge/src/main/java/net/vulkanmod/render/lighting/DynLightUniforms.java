// [DELTA] L2-Vulkan (2026-10-19): UBO de la luz dinamica/coloreada para el backend VULKAN.
//
// DOS vec4 std140, registrados en `Uniforms.setupDefaultUniforms()` como "u_DynLight" y
// "u_DynLightParams". Van AL FINAL del bloque `layout(binding = 1) uniform UBO { ... }` del
// fragment shader (stage FRAGMENT) del terreno, con este layout FIJO (contrato):
//
//   u_DynLight       xyz = posicion de la fuente en MUNDO RELATIVO A CAMARA y SIN ROTAR, w = intensidad (0 = inerte)
//   u_DynLightParams x   = radio en bloques, yzw = color rgb de la luz
//
// ESPACIO (ojo, no es "view space"): el GLSL que aterrizo en terrain.fsh, terrain_fade.fsh y
// shadow_terrain_tint.fsh compara contra `worldPos`/`v_FragViewPos`, y en el backend Vulkan esos
// fragmentos son mundo relativo a camara SIN rotar (el vertex arma la posicion con el push constant
// `ChunkOffset = origen del area - camara`: DrawBuffers.updateChunkAreaOrigin) porque el UBO del
// vertex NO tiene ModelViewMat. Rotar el vector (view space, como si necesita el camino GL) haria
// que la distancia al fragmento salga mal salvo mirando al norte.
//
// std140: cada vec4 ocupa 16 bytes alineados a 16 => despues de `vec3 FogSunDir` (que ocupa 12 bytes
// en su ranura de 16) el primero cae en el offset 64 y el segundo en el 80 (bloque de 96 bytes).
// El orden y el tamano del lado Java NO son cosmeticos: `AlignedStruct.Builder` calcula offsets y el
// `range` del descriptor desde la lista de campos, y `PipelineFactory` la arma por REFLEXION de la
// clase anidada @Ubo => el struct Java y el bloque GLSL tienen que ser el MISMO layout.
//
// El valor NO se arma aca: se lee de `DynLightState` (estado compartido, backend-agnostico) que llena
// `DynLightSource` una vez por frame. Clase separada del calculo por el mismo motivo que
// `DepthEdgeUniforms` esta separado de `DepthEdgeAA`: aca se aloca MappedBuffer (LWJGL) y el calculo
// puro no debe cargarla. (o^_^o)
package net.vulkanmod.render.lighting;

import net.vulkanmod.vulkan.util.MappedBuffer;
import team.visceral.organellium.render.chunk.DynLightState;

public final class DynLightUniforms {

    private static final MappedBuffer DYN_LIGHT = new MappedBuffer(4 * Float.BYTES);
    private static final MappedBuffer DYN_LIGHT_PARAMS = new MappedBuffer(4 * Float.BYTES);

    private DynLightUniforms() {
    }

    /** Primer vec4 del par (posicion en espacio de vista + intensidad). */
    public static MappedBuffer dynLight() {
        return DYN_LIGHT;
    }

    /** Segundo vec4 del par (radio en bloques + color rgb). */
    public static MappedBuffer dynLightParams() {
        return DYN_LIGHT_PARAMS;
    }

    /**
     * Escribe el par de uniforms del frame. La llama el feed por frame del backend Vulkan
     * (`team.visceral.organellium.render.lighting.VulkanDynLightFeed`) DESPUES de
     * `DynLightSource.update()`.
     *
     * <p>Con la fuente apagada (o sin fuente en la mano) se escriben CEROS explicitos: no alcanza con
     * confiar en `DynLightState.data()`, porque `set(..., intensidad 0, ...)` deja el arreglo con los
     * valores del frame anterior a proposito (apaga el flag y no lo toca). w = 0 es el kill-switch
     * del termino en el shader => look vanilla exacto.</p>
     */
    public static void update() {
        boolean on = DynLightState.isActive();
        float[] d = DynLightState.data();
        // [DELTA] L2-Vulkan: la POSICION sale de `worldData()` (mundo relativo a camara, SIN rotar),
        // NO de `data()`: el GLSL que aterrizo en terrain.fsh / terrain_fade.fsh /
        // shadow_terrain_tint.fsh compara contra `worldPos`/`v_FragViewPos`, que en el backend Vulkan
        // es mundo relativo a camara (el vertex arma la posicion con el push constant
        // `ChunkOffset = origen del area - camara`, DrawBuffers.updateChunkAreaOrigin) y NO hay
        // ModelViewMat. Con la forma rotada (view space) la distancia sale mal salvo mirando al norte.
        // Intensidad y color son iguales en los dos espacios.
        float[] w = DynLightState.worldData();

        DYN_LIGHT.putFloat(0, on ? w[0] : 0.0f);
        DYN_LIGHT.putFloat(4, on ? w[1] : 0.0f);
        DYN_LIGHT.putFloat(8, on ? w[2] : 0.0f);
        DYN_LIGHT.putFloat(12, on ? d[3] : 0.0f);

        DYN_LIGHT_PARAMS.putFloat(0, DynLightState.RADIUS);
        DYN_LIGHT_PARAMS.putFloat(4, on ? d[4] : 0.0f);
        DYN_LIGHT_PARAMS.putFloat(8, on ? d[5] : 0.0f);
        DYN_LIGHT_PARAMS.putFloat(12, on ? d[6] : 0.0f);
    }
}
