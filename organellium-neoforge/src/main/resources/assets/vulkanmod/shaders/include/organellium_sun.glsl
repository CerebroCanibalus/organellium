// [DELTA] Organellium (2026-10-19) - F-SUN: LA SOMBRA DEL SOL/LUNA (CSM) en el terreno.
//
// QUE ES: el CSM (cascaded shadow map) DEL SOL/LUNA. El vendor ya lo renderiza (3 cascadas, radios
// 24/48/48 bloques con la config por defecto, resolucion 1024..2560) y las ENTIDADES YA ENTRAN => la
// silueta de los mobs sale GRATIS. Aca solo se MUESTREA.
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
//
// ------------------------------------------------------------------------------
// LOS NUMEROS DEL CSM (medidos 2026-10-19, `ShadowMap.computeCascade`)
// ------------------------------------------------------------------------------
//   EYE        = 150   -> la camara de sombra esta 150 bloques de la CAMARA, por el eje del sol.
//   HALF_DEPTH = 120   -> la ortho cubre el eje del sol entre -120 y +120 desde la camara.
//   R(i)       = cascadeRadius(i) = (24, 48, 48) con `shadowDistance = 48` (la config por defecto).
//   La ortho de la cascada i es `setOrtho(-R, -R, R, R, 30, 270)`: un CUADRADO de lado 2R centrado en
//   la camara (NO un disco) => el borde de la cascada son 4 rectas => en el mundo se ven como LINEAS.
//
// ------------------------------------------------------------------------------
// LOS TRES ERRORES QUE PRODUCIA EL "CORTE DIAGONAL GIGANTE" (diagnostico 2026-10-19)
// ------------------------------------------------------------------------------
// (1) LA POSICION DE LA BUSQUEDA. El mapa de sombras esta en el espacio RELATIVO A LA CAMARA DE
//     SOMBRA (el terreno se dibuja con `ChunkOffset = origen - camara` y la MVP del sol). El fragmento
//     llega como `rel` (relativo a la camara de la PANTALLA). Para pasar de uno al otro:
//         shadowRel = rel + (FogCameraPos - FogShadowCameraPos)
//     `FogCameraPos` (la camara de pantalla) SOLO se captura con el post-proceso del vendor o el TAA
//     encendidos (`LevelRendererMixin`), y con la config de Organellium NO se captura nunca => vale
//     (0,0,0) => `shadowRel = rel - camara` => el fragmento se busca en el lugar equivocado (lejos de
//     la cascada) => la sombra aparece desplazada y el borde de la cascada aparece en cualquier parte.
//     ARREGLO: capturar `FogCameraPos` y `FogSunDir` TODOS los frames (ver `VulkanDynLightFeed`).
// (2) EL BORDE DE LA CASCADA. Fuera del cuadrado de la cascada no hay dato => el fragmento se ve "al
//     sol". Con un corte seco, ese borde (una recta en el mundo) se ve COMO UNA LINEA GIGANTE
//     cruzando el paisaje (y el agua). ARREGLO: la sombra se apaga de forma PROGRESIVA en la franja
//     exterior del mapa (`ORG_SUN_EDGE_FADE`): el borde desaparece.
// (3) EL SESGO Y EL OFFSET POR NORMAL. Dependen de `FogSunDir` (la direccion de la luz). Con
//     `FogSunDir = (0,0,0)` el `ndl` sale 0.05 (el minimo) => el sesgo es el maximo (0.001 en ndc =
//     0.48 bloques con el rango de profundidad del vendor) y el offset por normal se va 4.35 texeles
//     en vez de ~1.5 => la sombra se "despega" de la superficie. ARREGLO: el mismo que (1).

// Taps: 8 de busqueda de bloqueadores + 20 de PCF.
//
// [DELTA] (2026-11-17) ERAN 8 + 8 CON EL DISCO FIJO DE 12 PUNTOS DEL VENDOR. El General lo describio
// exacto: "las sombras se ven rotas, muy ruidosas y caoticas". La causa es aritmetica: el radio de la
// penumbra llega a **24 texeles** (`penumbra = clamp(gap*260, 1.4, 24)`) y con OCHO muestras en un disco
// de radio 24 texeles el patron se ve como manchas. El vendor usa 32 en su pase aparte; aqui 20 en el
// mismo pase y con un disco de Vogel GENERADO (no una tabla de 12): las muestras quedan repartidas y la
// penumbra es un degradado, no un ruido. (x_x)
#define ORG_SUN_SEARCH 8
#define ORG_SUN_PCF 20

/**
 * [DELTA] (2026-11-17) El disco de Vogel de `n` puntos, generado: `r = raiz((i+0.5)/n)`, angulo dorado.
 * Es de baja discrepancia para cualquier `n` (la tabla del vendor solo tenia 12 y de ahi no se podia
 * pasar a 20 sin inventar puntos). (o_-)
 */
vec2 orgVogel(int i, int n) {
    float r = sqrt((float(i) + 0.5) / float(n));
    float theta = float(i) * 2.39996323;      // angulo dorado
    return vec2(cos(theta), sin(theta)) * r;
}

// Mezcla entre cascadas: el vendor empieza a mezclar al 82% del radio de la cascada (para tapar el
// borde donde acaba el detalle de la cascada y empieza la siguiente).
const float ORG_SUN_BLEND = 0.82;

// EL PISO DE LA SOMBRA: la sombra del sol NO es negra. El termino de CIELO del lightmap es el sol MAS
// el cielo difuso; si la sombra lo multiplicara por 0, el area en sombra quedaria NEGRA (y en una
// cueva con la ventana tapada, negra del todo). Con este piso, la sombra es un oscurecimiento claro
// (la luz del cielo sigue entrando) y la SILUETA de un mob se lee sin tapar el suelo.
// [DELTA] (2026-11-17) 0,45 -> 0,35. Con 0,45 la sombra solo bajaba al 45 % de la luz de cielo y el
// General lo describio exacto: "no se ven oscuras, simplemente como que no iluminan". No se leia como una
// SOMBRA. Al 35 % sigue sin ser negra (la luz difusa del cielo entra) pero ya es un oscurecimiento que se
// ve. (o_-)
const float ORG_SUN_MIN = 0.35;

// EL BORDE DE LA CASCADA, sin corte seco. La franja en la que la sombra se apaga, como fraccion del
// LADO del mapa (0.10 => el 10% de cada lado: 2.4 bloques en la cascada 0 y 4.8 en la cascada 2).
// Con 0 (corte seco) el borde del cuadrado de la cascada se ve como una LINEA recta en el mundo.
const float ORG_SUN_EDGE_FADE = 0.10;

// EL SOL EN EL HORIZONTE. El vendor NO re-renderiza el mapa cuando el sol esta a menos de ~1 grado
// del horizonte (`renderShadowMap`: `ly <= 0.02` => return) => el mapa que queda es el VIEJO. Con este
// fade la sombra se apaga de forma progresiva en vez de quedar congelada en la imagen vieja.
const float ORG_SUN_HORIZON_LO = 0.03;
const float ORG_SUN_HORIZON_HI = 0.15;

/**
 * Una cascada. Devuelve 1.0 = totalmente iluminada, 0.0 = totalmente en sombra.
 *   rel      = posicion del fragmento RELATIVA A LA CAMARA (mismo espacio que `worldPos` del terreno)
 *   N        = normal geometrica (no hace falta que apunte al sol: se corrige abajo)
 *   tex      = la imagen de profundidad de la cascada
 *   mvp      = la matriz de la cascada (la del vendor, capturada durante el pase)
 *   texel    = 1 / resolucion de la cascada
 *   worldTexel = el tamano de UN texel en unidades de mundo (para el offset por normal)
 *   fadeUv   = anchura de la franja de apagado en el BORDE del mapa (en uv)
 */
float orgCascadeLit(vec3 rel, vec3 N, sampler2D tex, mat4 mvp, float texel, float worldTexel, float fadeUv) {
    // La direccion de la luz. `FogSunDir` puede venir en CERO si nadie lo capturo (ver el diagnostico
    // (3) de arriba): sin direccion no hay sesgo ni offset => se devuelve "al sol" (y no NaN).
    vec3 sunRaw = FogSunDir.y >= 0.0 ? FogSunDir : -FogSunDir;
    float sunLen2 = dot(sunRaw, sunRaw);
    if (sunLen2 < 1.0e-8) {
        return 1.0;
    }
    vec3 lightDir = sunRaw * inversesqrt(sunLen2);
    vec3 No = dot(N, lightDir) < 0.0 ? -N : N;      // la normal hacia la luz
    float ndl = max(dot(No, lightDir), 0.05);
    // `rel` es relativo a la camara de PANTALLA; el MVP de la cascada es el de la CAMARA DE SOMBRA
    // => hay que pasar de un espacio al otro (si no, la busqueda se hace en `rel - camara`).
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
    // EL BORDE, sin corte seco: la sombra se apaga en la franja exterior del mapa. Sin esto, el
    // borde del cuadrado de la cascada es una LINEA recta cruzando el paisaje (el reporte).
    float edge = min(min(uv.x, 1.0 - uv.x), min(uv.y, 1.0 - uv.y));
    float cover = smoothstep(0.0, fadeUv, edge);
    if (cover <= 0.0) {
        return 1.0;
    }
    float bias = clamp(0.0003 / ndl, 0.00012, 0.0010);
    float d = ndc.z - bias;
    // BUSQUEDA DE BLOQUEADORES: si en el entorno inmediato no hay nada mas cerca que el fragmento,
    // esta en pleno sol => se sale aqui (el caso normal: 8 taps y listo).
    float searchR = 5.0 * texel;
    float blockerSum = 0.0;
    float blockers = 0.0;
    for (int i = 0; i < ORG_SUN_SEARCH; i++) {
        float occ = texture(tex, uv + orgVogel(i, ORG_SUN_SEARCH) * searchR).r;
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
    // [DELTA] (2026-11-17) EL TOPE DE LA PENUMBRA ERA 24 TEXELES: con 8 muestras eso es un disco
    // practicamente vacio y se ve como MANCHAS ("ruidosas y caoticas"). 14 texeles con 20 muestras da un
    // degradado continuo sin lavar la sombra.
    float penumbra = clamp(gap * 260.0, 1.4, 14.0) * texel;
    float sum = 0.0;
    for (int i = 0; i < ORG_SUN_PCF; i++) {
        vec2 o = orgVogel(i, ORG_SUN_PCF) * penumbra;
        sum += d > texture(tex, uv + o).r ? 0.0 : 1.0;
    }
    return mix(1.0, sum / float(ORG_SUN_PCF), cover);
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
    // El sol en el horizonte: el mapa de sombras NO se re-renderiza (el vendor corta el pase) =>
    // el mapa que hay es el viejo => la sombra se apaga en vez de quedar congelada.
    float sunUp = abs(FogSunDir.y);
    float strength = smoothstep(ORG_SUN_HORIZON_LO, ORG_SUN_HORIZON_HI, sunUp);
    if (strength <= 0.0) {
        return 1.0;
    }
    float texel = 1.0 / res;
    float dist = length(rel);
    float s0 = FogShadowSplits.x;
    float s1 = FogShadowSplits.y;
    float wt0 = 2.0 * s0 / res;
    float wt1 = 2.0 * s1 / res;
    float wt2 = 2.0 * FogShadowSplits.z / res;
    // La franja de apagado del BORDE, en uv. Es una fraccion del LADO del mapa (2R) => el mismo
    // `fadeUv` para las tres cascadas (la franja escala con la cascada).
    float fadeUv = ORG_SUN_EDGE_FADE;
    float lit;
    if (dist < s0) {
        lit = orgCascadeLit(rel, N, Sampler7, FogShadowMVP0, texel, wt0, fadeUv);
        float bs = s0 * ORG_SUN_BLEND;
        if (dist > bs && s0 > bs) {
            float l1 = orgCascadeLit(rel, N, Sampler8, FogShadowMVP1, texel, wt1, fadeUv);
            lit = mix(lit, l1, (dist - bs) / (s0 - bs));
        }
    } else if (dist < s1) {
        lit = orgCascadeLit(rel, N, Sampler8, FogShadowMVP1, texel, wt1, fadeUv);
        float bs = s1 * ORG_SUN_BLEND;
        if (dist > bs && s1 > bs) {
            float l2 = orgCascadeLit(rel, N, Sampler9, FogShadowMVP2, texel, wt2, fadeUv);
            lit = mix(lit, l2, (dist - bs) / (s1 - bs));
        }
    } else {
        lit = orgCascadeLit(rel, N, Sampler9, FogShadowMVP2, texel, wt2, fadeUv);
    }
    // El piso de la sombra (ver ORG_SUN_MIN): en sombra no es negro, es el cielo difuso.
    return mix(1.0, mix(ORG_SUN_MIN, 1.0, lit), strength);
}
