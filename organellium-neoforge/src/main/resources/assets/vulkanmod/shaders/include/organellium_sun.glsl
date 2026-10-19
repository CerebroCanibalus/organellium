// [DELTA] Organellium (2026-10-19) - F-SUN: LA SOMBRA DEL SOL/LUNA (CSM) en el terreno.
//
// QUE ES: el CSM (cascaded shadow map) DEL SOL/LUNA. El vendor ya lo renderiza (3 cascadas, radios
// 24/48/48 bloques, resolucion 1024..2560) y las ENTIDADES YA ENTRAN => la silueta de los mobs sale
// GRATIS. Aca solo se MUESTREA.
//
// POR QUE HACE FALTA MUESTREARLO NOSOTROS: el lightmap de vanilla ya trae la sombra que echa el
// TERRENO (su sky light es una altura, no una direccion), asi que el CSM no re-hace la luz del terreno:
// aporta (a) la SILUETA de las entidades (hoy los mobs no proyectan nada) y (b) el caracter
// DIRECTIONAL (la sky light de MC es un degradado vertical, no la sombra con el angulo solar). De noche
// el mismo mapa sirve para la LUNA (el vendor siempre apunta la camara de sombra hacia arriba).
//
// EL CODIGO ES DEL VENDOR (`radiance_light.fsh`, `cascadeLit`/`sampleCascades`), REDUCIDO: el vendor
// usa 12 + 32 taps (44 por fragmento, en un pase aparte); aqui 8 + 8, y con un salto temprano cuando
// no hay nada que ocluya (el caso normal: fragmento al sol).
//
// OJO: `u_OrgSunShadow`, los uniforms del sol y los samplers 7/8/9 tienen que estar declarados ANTES
// de este include (en el UBO y los samplers de cada .fsh).
//
// LA REGLA (requisito del General): la sombra se aplica SOLO al termino de CIELO. Al termino por pixel
// de las entidades NO => un mob no se oscurece con su propia silueta.

// Taps: 8 de busqueda de bloqueadores + 8 de PCF. El vendor usa 12 + 32 (44): aqui la mitad, con el
// mismo disco de Vogel (la distribucion ya es de baja discrepancia).
#define ORG_SUN_SEARCH 8
#define ORG_SUN_PCF 8

// El disco de Vogel de 12 puntos del vendor (copiado literal: la misma secuencia => mismo patron de
// discrepancia y, por tanto, mismo aspecto de la penumbra).
const vec2 ORG_VOGEL[12] = vec2[](
    vec2(0.20412, 0.00000), vec2(-0.26070, 0.23882), vec2(0.03990, -0.45469), vec2(0.32859, 0.42859),
    vec2(-0.60301, -0.10666), vec2(0.57123, -0.36337), vec2(-0.19106, 0.71075), vec2(-0.36438, -0.70159),
    vec2(0.79056, 0.28871), vec2(-0.82244, 0.33949), vec2(0.39647, -0.84724), vec2(0.29298, 0.93407)
);

// Mezcla entre cascadas: el vendor empieza a mezclar al 82% del radio de la cascada (para tapar el
// borde donde acaba el detalle de la cascada y empieza la siguiente).
const float ORG_SUN_BLEND = 0.82;

// EL PISO DE LA SOMBRA: la sombra del sol NO es negra. El termino de CIELO del lightmap es el sol MAS
// el cielo difuso; si la sombra lo multiplicara por 0, el area en sombra quedaria NEGRA (y en una
// cueva con la ventana tapada, negra del todo). Con este piso, la sombra es un oscurecimiento claro
// (la luz del cielo sigue entrando) y la SILUETA de un mob se lee sin tapar el suelo.
const float ORG_SUN_MIN = 0.45;

/**
 * Una cascada. Devuelve 1.0 = totalmente iluminada, 0.0 = totalmente en sombra.
 *   rel      = posicion del fragmento RELATIVA A LA CAMARA (mismo espacio que `worldPos` del terreno)
 *   N        = normal geometrica (no hace falta que apunte al sol: se corrige abajo)
 *   tex      = la imagen de profundidad de la cascada
 *   mvp      = la matriz de la cascada (la del vendor, capturada durante el pase)
 *   texel    = 1 / resolucion de la cascada
 *   worldTexel = el tamaño de UN texel en unidades de mundo (para el offset por normal)
 */
float orgCascadeLit(vec3 rel, vec3 N, sampler2D tex, mat4 mvp, float texel, float worldTexel) {
    vec3 lightDir = normalize(FogSunDir.y >= 0.0 ? FogSunDir : -FogSunDir);
    vec3 No = dot(N, lightDir) < 0.0 ? -N : N;      // la normal hacia la luz
    float ndl = max(dot(No, lightDir), 0.05);
    // `rel` es relativo a la camara; el MVP de la cascada es el de la CAMARA DE SOMBRA => se resta el
    // desplazamiento entre las dos camaras.
    vec3 shadowRel = rel + (FogCameraPos - FogShadowCameraPos);
    // Offset por normal: la sombra no se "pega" a la superficie (el sesgo grows con la inclinacion).
    shadowRel += No * worldTexel * (1.5 + 3.0 * (1.0 - ndl));
    vec4 sc = mvp * vec4(shadowRel, 1.0);
    if (sc.w <= 0.0) {
        return 1.0;
    }
    vec3 ndc = sc.xyz / sc.w;
    if (ndc.z < 0.0 || ndc.z > 1.0) {
        return 1.0;                                  // fuera del rango de profundidad => sin sombra
    }
    vec2 uv = vec2(ndc.x * 0.5 + 0.5, 0.5 - ndc.y * 0.5);
    if (uv.x <= 0.0 || uv.x >= 1.0 || uv.y <= 0.0 || uv.y >= 1.0) {
        return 1.0;                                  // fuera del mapa de la cascada => sin sombra
    }
    float bias = clamp(0.0003 / ndl, 0.00012, 0.0010);
    float d = ndc.z - bias;
    // BUSQUEDA DE BLOQUEADORES: si en el entorno inmediato no hay nada mas cerca que el fragmento,
    // esta en pleno sol => se sale aqui (el caso normal: 8 taps y listo).
    float searchR = 5.0 * texel;
    float blockerSum = 0.0;
    float blockers = 0.0;
    for (int i = 0; i < ORG_SUN_SEARCH; i++) {
        float occ = texture(tex, uv + ORG_VOGEL[i] * searchR).r;
        if (occ < d) {
            blockerSum += occ;
            blockers += 1.0;
        }
    }
    if (blockers <= 0.0) {
        return 1.0;
    }
    // PENUMBRA: cuanto mas lejos esta el bloqueador, mas abierta es la sombra.
    float gap = max(0.0, d - blockerSum / blockers);
    float penumbra = clamp(gap * 260.0, 1.4, 24.0) * texel;
    float sum = 0.0;
    for (int i = 0; i < ORG_SUN_PCF; i++) {
        vec2 o = ORG_VOGEL[i + 4] * penumbra;
        sum += d > texture(tex, uv + o).r ? 0.0 : 1.0;
    }
    return sum / float(ORG_SUN_PCF);
}

/**
 * La visibilidad del sol/luna en un punto: 1.0 = al sol, 0.0 = en sombra.
 * Elige cascada por la distancia al jugador y MEZCLA en el borde (para que no se vea el corte).
 */
float orgSunVisibility(vec3 rel, vec3 N) {
    if (u_OrgSunShadow <= 0.0) {
        return 1.0;
    }
    float res = FogShadowResolution;
    if (res <= 0.0) {
        return 1.0;                                  // el mapa de sombras no esta listo
    }
    float texel = 1.0 / res;
    float dist = length(rel);
    float s0 = FogShadowSplits.x;
    float s1 = FogShadowSplits.y;
    float wt0 = 2.0 * s0 / res;
    float wt1 = 2.0 * s1 / res;
    float wt2 = 2.0 * FogShadowSplits.z / res;
    float lit;
    if (dist < s0) {
        lit = orgCascadeLit(rel, N, Sampler7, FogShadowMVP0, texel, wt0);
        float bs = s0 * ORG_SUN_BLEND;
        if (dist > bs && s0 > bs) {
            float l1 = orgCascadeLit(rel, N, Sampler8, FogShadowMVP1, texel, wt1);
            lit = mix(lit, l1, (dist - bs) / (s0 - bs));
        }
    } else if (dist < s1) {
        lit = orgCascadeLit(rel, N, Sampler8, FogShadowMVP1, texel, wt1);
        float bs = s1 * ORG_SUN_BLEND;
        if (dist > bs && s1 > bs) {
            float l2 = orgCascadeLit(rel, N, Sampler9, FogShadowMVP2, texel, wt2);
            lit = mix(lit, l2, (dist - bs) / (s1 - bs));
        }
    } else {
        lit = orgCascadeLit(rel, N, Sampler9, FogShadowMVP2, texel, wt2);
    }
    // El piso de la sombra (ver ORG_SUN_MIN): en sombra no es negro, es el cielo difuso.
    return mix(ORG_SUN_MIN, 1.0, lit);
}
