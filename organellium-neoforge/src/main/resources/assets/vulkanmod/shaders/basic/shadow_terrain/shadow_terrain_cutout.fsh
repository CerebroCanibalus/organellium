#version 450

layout(binding = 2) uniform sampler2D Sampler0;

layout(binding = 1) uniform UBO {
    vec4 FogColor;
    float FogStart;
    float FogEnd;
    float AlphaCutout;
    // [DELTA] L2-Vulkan: interfaz de la luz dinamica (mismos dos miembros que el resto del arbol y
    // que ShadowTerrainPipelineBase.FragmentUbo en Java). Este pase es SOLO PROFUNDIDAD (el
    // fragment shader no escribe color) => el TERMINO no se puede aplicar aca todavia; los miembros
    // quedan listos para el trabajo de la SOMBRA 2D. Sin uso, el compilador puede eliminarlos.
    vec4 u_DynLight;        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParams;  // x = radio en bloques, yzw = color rgb de la luz
    // [DELTA] L2-Vulkan multi-fuente (2026-10-19): mismos DOS arrays que el resto del arbol y que
    // `ShadowTerrainPipelineBase.FragmentUbo` (align 16 B / 128 B = `vec4[8]` std140). Este pase es
    // SOLO PROFUNDIDAD => no hay color que tintar todavia; sin uso, el compilador puede eliminarlos.
    vec4 u_DynLightArray[8];        // xyz = posicion de la fuente, w = intensidad
    vec4 u_DynLightParamsArray[8];  // x = radio en bloques, yzw = color rgb de la luz
};

layout(location = 0) in vec4 vertexColor;
layout(location = 1) in vec2 texCoord0;
// [DELTA] FASE A TAMIZ (2026-12-24): rect y repeticion de los quads greedy. (o_-)
layout(location = 3) flat in vec4 tileAM;
layout(location = 4) flat in vec2 vTileRepeat;

// [DELTA] FASE A TAMIZ (2026-12-24): UV de un quad greedy (identico a terrain.fsh). (o_-)
vec2 orgUvGreedyS(vec2 uv) {
    if (vTileRepeat.x + vTileRepeat.y <= 2.5) {
        return uv;
    }
    vec2 inTile = (uv - tileAM.xy) / max(tileAM.zw, vec2(1e-6));
    vec2 t = inTile * vTileRepeat;
    vec2 w = mix(inTile, t - floor(t), step(1.5, vTileRepeat));
    // sin clamp extra: en el borde del sprite el uv es EXACTAMENTE el del quad original. (o_-)
    return tileAM.xy + w * tileAM.zw;
}

void main() {
    // Cutout alpha test only; depth of surviving fragments is the output.
    float alpha = ((vTileRepeat.x + vTileRepeat.y <= 2.5)
        ? texture(Sampler0, orgUvGreedyS(texCoord0))
        : textureGrad(Sampler0, orgUvGreedyS(texCoord0), dFdx(texCoord0) * vTileRepeat,
                dFdy(texCoord0) * vTileRepeat)).a * vertexColor.a;
    if (alpha < AlphaCutout) {
        discard;
    }
}
