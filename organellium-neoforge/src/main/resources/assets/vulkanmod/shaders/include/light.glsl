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
    // [DELTA] R0 (2026-11-24) **DE DONDE SALE ESTE `uv` (y por que 4 y 12 son los offsets).**
    //
    // La cadena, verificada en codigo:
    //   1. vanilla `LightTexture.pack(block, sky)` = `block << 4 | sky << 20` (niveles 0..15).
    //   2. el terreno usa `COMPRESSED_TERRAIN` (lo fija `RadiancePipeline`), asi que
    //      `VertexBuilder.CompressedVertexBuilder` mete la luz en un SHORT:
    //      `l = (short) (((light >>> 8) & 0xFF00) | (light & 0xFF))`
    //      => el bloque queda en 4..7 y el cielo en 12..15.
    //   3. ese short es el 4o de la POSICION, o sea `Position.a`, y llega al shader con EXTENSION DE
    //      SIGNO (por eso a cielo y bloque llenos vale -1 y sus bits altos son unos).
    //
    // Puerta: `LightPackingTest` (ejecuta esa aritmetica y vigila los dos lados). OJO: en este
    // formato NI 16..19 NI 20..23 son el cielo; 20..23 seria el offset del pack de vanilla SIN
    // comprimir y 16..19 es parte de la extension de signo (coincide a cielo lleno, que es lo que
    // me hizo perder una corrida). (x_x)
    const ivec2 lm = ivec2(bitfieldExtract(uv, 4, 4), bitfieldExtract(uv, 12, 4));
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
    return texelFetch(lightMap, ivec2(0, bitfieldExtract(uv, 12, 4)), 0);   // [DELTA] R0: cielo en 12..15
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
