// [DELTA] Organellium (2026-10-19) - vendor Volcanic: LUZ DINAMICA/COLOREADA en el UBO del terreno.
// Los 2 vec4 nuevos van AL FINAL del FragmentUbo (offsets 64/80; el bloque pasa de 64 a 96 bytes) y
// el GLSL de terrain.fsh / terrain_fade.fsh tiene que declararlos IGUAL y AL FINAL. El marcador va en
// la CABECERA a proposito: el detector de MODULES.md lo busca en el header, no en el cuerpo.
package net.vulkanmod.rendergraph.radiance.pipeline.terrain;

import net.vulkanmod.vulkan.shader.pipeline.PushConstantBlock;
import net.vulkanmod.vulkan.shader.pipeline.Sampler;
import net.vulkanmod.vulkan.shader.pipeline.Stage;
import net.vulkanmod.vulkan.shader.pipeline.Ubo;
import net.vulkanmod.vulkan.shader.pipeline.Uniform;
import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.joml.Vector4f;

/** Bindings shared by the terrain draw pipeline. */
abstract class TerrainPipelineBase {

    @Ubo(stage = Stage.VERTEX, binding = 0)
    static class VertexUbo {
        Matrix4f MVP;
        float WindTime;
        float WindStrength;
        Vector3f CameraWorldPos;
        // [DELTA] C2-fix (2026-10-19): 1 = el CAMPO es dueno del nivel de bloque => el VERTEX muestrea
        // la COLUMNA DE CIELO de la tabla (si no, la misma luz entraria dos veces). 0 = el campo no
        // corre => lectura de vanilla (bloque + cielo), que es lo que hace que el kill-switch
        // `organellium.light.field=false` deje el mundo como estaba.
        // std140: `vec3 CameraWorldPos` cae en la ranura 80..92 y este float en 92 => el bloque pasa de
        // 92 a 96 bytes. El GLSL de terrain.vsh / terrain_fade.vsh lo declara IGUAL y AL FINAL.
        // (Es el unico consumidor de este VertexUbo: los pipelines de SOMBRA tienen el suyo,
        // ShadowTerrainPipelineBase.VertexUbo, y usan shadow_terrain.vsh.)
        float u_FieldSky;
        // [DELTA] C2c (2026-10-19): ORIGEN de la caja del CAMPO, en bloques y RELATIVO A LA CAMARA
        // (xyz) + flag de habilitado (w). Va AL FINAL: std140 deja `u_FieldSky` en 92 y este vec4 cae
        // en 96 (el bloque pasa de 96 a 112 bytes). El GLSL tiene que declararlo IGUAL y AL FINAL.
        //
        // POR QUE EL VERTICE LO NECESITA: el campo se aplica POR VERTICE (smooth lighting de vanilla:
        // la luz se promedia en las esquinas de cada cara => suave, sin los escalones de 2 bloques que
        // se veian al muestrearlo por fragmento). El fragment solo lo lee en el modo debug.
        //
        // El VALOR es el mismo que el del fragment (se resuelve por nombre contra
        // `Uniforms.vec4f_uniformMap`): los dos lados o ninguno.
        Vector4f u_OrgField;
        // [DELTA] F0 (2026-10-19): la MISMA origen de la caja, en SECCIONES DE MUNDO (xyz) + 0 (w).
        // Va AL FINAL: el bloque pasa de 112 a 128 bytes (el vec4 cae en la ranura 28). El GLSL de
        // terrain.vsh / terrain_fade.vsh tiene que declararlo IGUAL y AL FINAL.
        //
        // POR QUE EL VERTICE LO NECESITA: el campo se aplica POR VERTICE y su muestreo usa el ANILLO
        // del atlas (el slot depende de la seccion de MUNDO de la muestra). Sin esta origen el vertex
        // tendria que deducirla de la camara => con dos camaras que difieren un instante, la luz se
        // correria un bloque en el borde de seccion.
        Vector4f u_OrgFieldSec;
        // [DELTA] D0 (2026-11-24): LAS CUATRO PERILLAS DE OSCURIDAD, como CUATRO `float` AL FINAL del
        // bloque (mismo patron que `u_FieldSky`: std140 las apila en 128, 132, 136 y 140 => el bloque
        // pasa de 128 a 144 bytes). El GLSL de terrain.vsh / terrain_fade.vsh las declara IGUAL y AL
        // FINAL, y los valores salen de `Oscuridad` por `Uniforms.vec1f_uniformMap` (los TRES lugares
        // o ninguno: campo Java + entrada del mapa + miembro GLSL).
        //
        // POR QUE EL VERTICE Y NO EL FRAGMENT: la luz se compone en el vertice (smooth lighting de
        // vanilla) y la oscuridad es un parametro de ESA composicion; aplicarla en el fragment seria
        // una segunda ley sobre el color ya multiplicado por la textura.
        float u_OrgNoche;      // escala de la luz de cielo nocturna (0..1.5)
        float u_OrgCuevas;     // fondo del ambiente donde no hay fuente (0..1)
        float u_OrgGamma;      // curva del extremo oscuro (0.7..1.6)
        float u_OrgOscuridad;  // 0 = identidad (el shader ni entra), 1 = aplicar
        // [DELTA] LUMINA (2026-11-30): **CUANTOS TAPS LEE EL VERTICE DEL TERRENO** (x = 8, 4 o 1;
        // yzw libres). Va AL FINAL como `vec4` y no como `float` a proposito: std140 redondea el
        // bloque a multiplo de 16 (un float en 144 dejaria el bloque declarado en 160 B mientras el
        // buffer de Java mide 148 => dos tamanos para el mismo bloque). Con el vec4 cae en 144 y el
        // bloque pasa de 144 a 160 en LOS DOS lados, sin relleno implicito. El GLSL de terrain.vsh /
        // terrain_fade.vsh lo declara IGUAL y AL FINAL, y el valor sale de `OrganelliumField.tapsBuf()`
        // por `Uniforms.vec4f_uniformMap`.
        //
        // POR QUE EXISTE: MEDIDO en el A/B sin tope de fps (`lagA..lagF`) el campo cuesta +10,00 ms
        // por frame y es TODO trabajo por vertice; con la rejilla centrada (`fr = 0,5`) los 8 corners
        // pesan 0,125, asi que ninguno cae en el `continue` de peso cero. 8 = identidad bit a bit.
        Vector4f u_OrgTaps;
    }

    @Ubo(stage = Stage.FRAGMENT, binding = 1)
    static class FragmentUbo {
        Vector4f FogColor;
        float FogStart;
        float FogEnd;
        float AlphaCutout;
        float PbrDebug;
        float CamilleActive;
        float GameTime;
        float SunAngle;
        Vector3f FogSunDir;
        // [DELTA] L2-Vulkan (2026-10-19): LUZ DINAMICA/COLOREADA. Los DOS vec4 van AL FINAL y en este
        // orden (layout FIJO, no reordenar): std140 deja a `vec3 FogSunDir` en la ranura 48..60 y el
        // primer vec4 cae en 64 (el segundo en 80) => el bloque pasa de 64 a 96 bytes. El GLSL de
        // terrain.fsh (y terrain_fade.fsh, que comparte este base) tiene que declararlos IGUAL y AL
        // FINAL del `layout(binding = 1) uniform UBO`. Los valores los resuelve el nombre contra
        // `Uniforms.vec4f_uniformMap` (Uniforms.java, entradas "u_DynLight"/"u_DynLightParams").
        Vector4f u_DynLight;
        Vector4f u_DynLightParams;
        // [DELTA] L2-Vulkan multi-fuente (2026-10-19): K = 8 fuentes mas cercanas como DOS arrays
        // paralelos de vec4, AL FINAL y DESPUES del par. `float[]` + `@Uniform(count = 32)` =>
        // `AlignedStruct` los ve como un bloque `float_array` (align 16 B, 128 B) = `vec4[8]` std140
        // (offsets 96..224 y 224..352; el bloque pasa de 96 a 352 bytes). El GLSL de terrain.fsh y
        // terrain_fade.fsh declara los DOS arrays IGUAL y AL FINAL del `uniform UBO`.
        @Uniform(count = 32)
        float[] u_DynLightArray;
        @Uniform(count = 32)
        float[] u_DynLightParamsArray;
        // [DELTA] L2 (2026-10-19): ORIGEN de la caja de ocupacion, en BLOQUES y RELATIVO A LA CAMARA
        // (xyz) + flag de habilitado (w). Va AL FINAL, despues de los arrays: std140 deja el bloque de
        // los arrays en 224..352 y este vec4 cae en 352 (el bloque pasa de 352 a 368 bytes). El GLSL de
        // terrain.fsh / terrain_fade.fsh tiene que declararlo IGUAL y AL FINAL del `uniform UBO`.
        // El shader NO puede derivar el origen solo: `worldPos` es relativo a la camara y el origen de
        // la caja es una posicion de mundo => hay que restarlos en la CPU y mandar el resultado.
        Vector4f u_OrgGrid;
        // [DELTA] C2 (2026-10-19): ORIGEN de la caja del CAMPO DE IRRADIANCIA, en BLOQUES y RELATIVO A LA
        // CAMARA (xyz) + flag de habilitado (w). Va AL FINAL, despues de `u_OrgGrid`: std140 deja ese en
        // 352 y este vec4 cae en 368 (el bloque pasa de 368 a 384 bytes). El GLSL de terrain.fsh /
        // terrain_fade.fsh tiene que declararlo IGUAL y AL FINAL del `uniform UBO`.
        // Mismo motivo que `u_OrgGrid`: `worldPos` es relativo a la camara y el origen es una posicion
        // de mundo => la resta se hace en la CPU.
        Vector4f u_OrgField;
        // [DELTA] 2026-10-19: ESCALA DEL POM (paralaje) del terreno. Un float DESPUES del ultimo vec4:
        // std140 deja `u_OrgField` en 368..384 y este cae en 384 (el bloque pasa de 384 a 400). El GLSL
        // de terrain.fsh / terrain_fade.fsh lo declara IGUAL y AL FINAL del `uniform UBO`.
        // 0 = sin paralaje, 1 = historico. Ver `PomScale` (kill-switch `-Dorganellium.render.pom=`).
        float u_OrgPom;
        // [DELTA] F-SUN (2026-10-19): SOMBRA DEL SOL/LUNA (el CSM del vendor, que ya existe: 3
        // cascadas, y las ENTIDADES ya entran => la silueta de los mobs sale gratis). Los 9 miembros
        // van AL FINAL, en este orden (layout FIJO, no reordenar): despues de `u_OrgPom` (float en 96)
        // cae `u_OrgSunShadow` en 97, y a partir de ahi los mat4 exigen alineacion de 16 B:
        //   u_OrgSunShadow 97 | FogShadowMVP0 100 | FogShadowMVP1 116 | FogShadowMVP2 132
        //   FogCameraPos 148 | FogShadowIntensity 151 | FogShadowResolution 152
        //   FogShadowCameraPos 156 | FogShadowSplits 160  => el bloque pasa de 388 a 652 bytes.
        // El GLSL de terrain.fsh / terrain_fade.fsh tiene que declararlos IGUAL y AL FINAL del
        // `uniform UBO` (los DOS o ninguno). Los valores se resuelven por NOMBRE contra
        // `Uniforms.mat4f/vec3f/vec1f_uniformMap` (los 8 del sol YA estan ahi; `u_OrgSunShadow` lo
        // registra Organellium). OJO: `FogSunDir` YA existe en este bloque (offset 48) => no duplicarlo.
        float u_OrgSunShadow;
        Matrix4f FogShadowMVP0;
        Matrix4f FogShadowMVP1;
        Matrix4f FogShadowMVP2;
        Vector3f FogCameraPos;
        float FogShadowIntensity;
        float FogShadowResolution;
        Vector3f FogShadowCameraPos;
        Vector3f FogShadowSplits;
        // [DELTA] F0 (2026-10-19): la MISMA origen de la caja, en SECCIONES DE MUNDO (xyz) + 0 (w).
        // Va AL FINAL, despues de los 9 miembros de F-SUN: el bloque pasa de 652 a 672 bytes (el vec4
        // cae en la ranura 164). El GLSL de terrain.fsh / terrain_fade.fsh tiene que declararlo IGUAL y
        // AL FINAL del `uniform UBO` (los DOS o ninguno).
        // POR QUE: el DDA de las entidades (`orgSolid`) lee la grilla de ocupacion, que con el ANILLO
        // esta indexada por la seccion de MUNDO => hay que saber que seccion del mundo es cada bloque.
        Vector4f u_OrgFieldSec;
    }

    @PushConstantBlock
    static class PushConstantsBlock {
        Vector3f ChunkOffset;
    }

    @Sampler(binding = 2) int Sampler0;
    @Sampler(binding = 3) int Sampler2;
    // [DELTA] L2 (2026-10-19): la GRILLA DE OCUPACION como textura, para el DDA del fragment.
    // Por que textura y no storage buffer: el camino grafico del vendor NO declara storage buffers
    // (Pipeline.java solo crea pools de UNIFORM_BUFFER_DYNAMIC y COMBINED_IMAGE_SAMPLER), asi que el
    // SSBO de L1 sirve para el compute y NO para aca. El slot 5 estaba libre (1 = overlay, 2 = lightmap,
    // 0/2/3 = samplers del terreno). El nombre del campo es el que resuelve el slot en el selector.
    @Sampler(binding = 5) int Sampler5;
    // [DELTA] C2 (2026-10-19): EL CAMPO DE IRRADIANCIA como textura, para que el fragment lo MUESTREE.
    // Mismo motivo que el slot 5 (el camino grafico no lee storage buffers) y mismo mecanismo: la textura
    // la escribe un COMPUTE (field_bake.csh) y el fragment solo la lee.
    @Sampler(binding = 6) int Sampler6;
    // [DELTA] F-SUN (2026-10-19): LAS 3 CASCADAS DEL CSM DEL SOL (el vendor las tiene en
    // `ShadowMap.getCascadeDepthImage(i)`; son POR FRAME => se re-bindean cada frame). Los slots 7/8/9
    // estaban libres (el selector de texturas tiene 12). OJO: el SLOT lo resuelve el NOMBRE del campo
    // (`SamplerTextureSlot`), no el binding => los nombres tienen que ser Sampler7/8/9.
    @Sampler(binding = 7) int Sampler7;
    @Sampler(binding = 8) int Sampler8;
    @Sampler(binding = 9) int Sampler9;
    // [DELTA] P8-bis (2026-10-21): LA SOMBRA DE LAS ENTIDADES A RESOLUCION DE BLOQUE (1 byte por
    // bloque), la escribe el compute `field_shadow` y la lee el VERTEX del terreno.
    // Por que el binding 10: los que ya estaban son 2 (Sampler0), 3 (Sampler2), 5 (la grilla de
    // ocupacion), 6 (el campo) y 7/8/9 (las cascadas del CSM del sol) => el 10 estaba libre.
    // OJO: el SLOT lo resuelve el NOMBRE del campo (`SamplerTextureSlot`), no el binding => el
    // nombre tiene que ser `Sampler10` (y el shader declara `layout (binding = 10) ... Sampler10`).
    @Sampler(binding = 10) int Sampler10;
    // [DELTA] (2026-11-15) LUMINA DISPERSA: LA TABLA DE PAGINAS DE LOS BRICKS (paso C1-b).
    //
    // QUE ES: una textura `1024 x 512 R32_UINT` (2 MB) donde cada texel es UNA entrada de la tabla
    // (`20 bits de etiqueta | 12 de slot`). El vertice del terreno pregunta por la clave de su brick y
    // resuelve en UNA lectura (`orgBrickLeer` en `include/organellium_brick.glsl`).
    //
    // POR QUE TEXTURA Y NO STORAGE BUFFER: el camino grafico del vendor solo declara
    // `COMBINED_IMAGE_SAMPLER` (ver la nota del slot 5, 2026-10-19). No es una preferencia.
    //
    // POR QUE EL 11: 0/2/3 (terreno), 5 (ocupacion), 6 (campo), 7/8/9 (cascadas del sol), 10 (sombra)
    // => el 11 es el ULTIMO libre del selector (`SamplerTextureSlot` llega a 11). El SLOT lo resuelve el
    // NOMBRE del campo, no el binding => el nombre tiene que ser `Sampler11`.
    //
    // ESTADO: DECLARADO Y SIN ENLAZAR todavia. Sin nadie que haga `bindOwnedTexture(11, ...)` el
    // selector sirve su blanco y el shader no lo consulta, asi que no cambia ni un pixel: el descriptor
    // se crea y su sitio queda reservado. Enlazarlo (crear la imagen + subir la tabla) es el paso que
    // necesita corrida (landmine 119). La puerta `BrickContractTest` vigila que Java, el selector y el
    // shader digan lo mismo desde ya.
    @Sampler(binding = 11) int Sampler11;
    // [DELTA] LUMINA PERF (2026-12-21): EL ATLAS DE ESQUINAS en el binding 12 (nombre `Sampler12`
    // => indice 12 del selector, `VTextureSelector.SIZE` = 13). Lo bindea Organellium cada frame en
    // `actualizarEsquinas`; con el atlas sin fresco el shader ni lo lee (tira z de `u_OrgTaps`). (o_-)
    @Sampler(binding = 12) int Sampler12;
}
