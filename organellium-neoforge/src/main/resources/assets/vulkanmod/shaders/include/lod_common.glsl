vec3 lod_geo_normal(vec3 camRelPos) {
    vec3 n = normalize(cross(dFdx(camRelPos), dFdy(camRelPos)));
    return dot(n, camRelPos) > 0.0 ? -n : n;
}

vec3 lod_atmosphere(vec3 color, float dist, vec3 fogColor, float fogStart, float fogEnd) {
    return mix(color, fogColor, smoothstep(fogStart, fogEnd, dist));
}

// [DELTA] MERMA (2026-12-24): dither ORDENADO 4x4 (Bayer) con fase temporal. Antes las bandas de
// mezcla de MERMA usaban ruido IGN de 1 bit pegado a la pantalla (gl_FragCoord): se veia como una
// trama rara sobre el terreno. El Bayer 4x4 es una trama ordenada y la fase (`fase`, canal w de
// ExternalLodFogColor) gira cada frame, asi el ojo integra el desvanecido en el tiempo.
// Devuelve un umbral en (0,1): se descarta si `fraccion >= umbral` (fade-out) o
// `umbral >= fraccion` (fade-in). (o_-)
float lod_bayer2(vec2 a) {
    a = floor(a);
    return fract(a.x * 0.5 + a.y * a.y * 0.75);
}

float lod_bayer4(vec2 fragCoord) {
    return lod_bayer2(fragCoord * 0.5) * 0.25 + lod_bayer2(fragCoord);
}

float lod_dither(vec2 fragCoord, float fase) {
    return fract(lod_bayer4(fragCoord) + 0.03125 + fase);
}

// [DELTA] MERMA (2026-12-24) APARICION: matriz Bayer 4x4 IDENTICA a la del fade de chunks de
// vanilla (`terrain_fade.fsh#bayer4x4`), SIN fase temporal: la tesela nueva aparece con el
// mismo patron fijo que una seccion de chunk recien cargada (400 ms), para que se vean iguales.
// (o_-)
float lod_bayer4_fijo(vec2 st) {
    int x = int(mod(st.x, 4.0));
    int y = int(mod(st.y, 4.0));
    float values[16] = float[16](
        0.0, 8.0, 2.0, 10.0,
        12.0, 4.0, 14.0, 6.0,
        3.0, 11.0, 1.0, 9.0,
        15.0, 7.0, 13.0, 5.0
    );
    return values[y * 4 + x] / 16.0; // (o_-)
}
