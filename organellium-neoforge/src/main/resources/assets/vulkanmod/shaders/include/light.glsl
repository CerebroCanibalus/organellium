//light.glsl
//#pragma once
const float MINECRAFT_LIGHT_POWER = (0.6);
const float MINECRAFT_AMBIENT_LIGHT = (0.4);

vec4 minecraft_mix_light(vec3 lightDir0, vec3 lightDir1, vec3 normal, vec4 color) {
    lightDir0 = normalize(lightDir0);
    lightDir1 = normalize(lightDir1);
    float light0 = max(0.0, dot(lightDir0, normal));
    float light1 = max(0.0, dot(lightDir1, normal));
    float lightAccum = min(1.0, fma((light0 + light1), MINECRAFT_LIGHT_POWER, MINECRAFT_AMBIENT_LIGHT));
    return vec4(color.rgb * lightAccum, color.a);
}

vec4 minecraft_sample_lightmap(sampler2D lightMap, ivec2 uv) {
    return texelFetch(lightMap, bitfieldExtract(uv, 4, 8), 0);
    //return texture(lightMap, clamp(uv / 256.0, vec2(0.5 / 16.0), vec2(15.5 / 16.0)));
}

vec4 sample_lightmap(sampler2D lightMap, ivec2 uv) {
    return texelFetch(lightMap, bitfieldExtract(uv, 4, 8), 0);
}

vec4 sample_lightmap2(sampler2D lightMap, uint uv) {
    // [DELTA] R0 (2026-11-24) **EL CIELO ESTA EN LOS BITS 16..19, NO EN 12..15.**
    //
    // El mesher empaqueta `packLightMap(sl, bl) = (sl << 16) | bl` (BlockRenderer: `light =
    // lights[idx]` y va al `a` de la POSICION del vertice). Con `bitfieldExtract(uv, 12, 4)` el
    // indice de cielo era SIEMPRE 0: el terreno leia la columna `cielo = 0` de la tabla, o sea que
    // el ciclo dia/noche no lo tocaba y `skyTerm` era una constante. MEDIDO con el instrumento de
    // packing: `(Position.a >> 16) & 15` = 15 a cielo abierto de medianoche (el nivel de cielo del
    // vertice) mientras el nibble 12..15 daba 0. El nibble del BLOQUE (4..7) ya estaba bien. (x_x)
    const ivec2 lm = ivec2(bitfieldExtract(uv, 4, 4), bitfieldExtract(uv, 16, 4));
    //    const ivec2 lm = ivec2(uv >> 12, (uv >> 4) & 0xF);
    return texelFetch(lightMap, lm, 0);
}

// [DELTA] C2-fix (2026-10-19): LA COLUMNA DE CIELO -- el TERRENO no lee el eje de BLOQUE.
//
// POR QUE EXISTE: el nivel de bloque lo lleva el CAMPO DE IRRADIANCIA (que ademas tiene color,
// oclusion y un fade largo) => si el terreno leyera los dos, la MISMA luz entraria DOS VECES (la
// doble cuenta que costo el crossfade).
//
// POR QUE NO SE PUSO EL EJE DE BLOQUE EN CERO EN LA TABLA (que era lo que se hacia antes): la tabla
// es UN objeto compartido, y su texel (bloque 15, cielo 15) es el que usan la UI (`FULL_BRIGHT`) y
// los ITEMS en la mano => ponerlo en cero dejaba la UI NEGRA de noche (MEDIDO con captura del
// General: "de noche toda la UI se oscurece"). Ignorando el eje ACA, el terreno no lee el bloque y
// el texel de la UI queda intacto. (⌒‿⌒)
vec4 sample_lightmap_sky(sampler2D lightMap, uint uv) {
    return texelFetch(lightMap, ivec2(0, bitfieldExtract(uv, 16, 4)), 0);   // [DELTA] R0: cielo en 16..19
}

float block_brightness(vec3 normal) {
    vec3 n = abs(normal);
    if (n.y >= n.x && n.y >= n.z) {
        return normal.y >= 0.0 ? 1.0 : 0.5;
    }
    if (n.z >= n.x) {
        return 0.8;
    }
    return 0.6;
}
