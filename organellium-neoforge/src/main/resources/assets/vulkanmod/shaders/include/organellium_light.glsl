// [DELTA] Organellium (2026-10-19) - modelo de luz PROPIO del backend VULKAN.
//
// POR QUE NO COPIAMOS VANILLA
//   Vanilla NO ilumina las texturas: les sube un MULTIPLICADOR PLANO de lightmap (por vertice, 16x16).
//   Consecuencia: luz roja sobre pasto verde da oscuro/negro (los canales que no se solapan multiplican
//   a cero), que NO es lo que hace la luz en la vida real.
//
// LOS 3 PEDIDOS DEL GENERAL, traducidos a matematica:
//   1. HUE SHIFT: la luz MUEVE EL TONO de la textura (no la multiplica por canales). Se trabaja en HSV,
//      que es el unico espacio donde "desplazar el tono" tiene sentido.
//      Ejemplo del General: verde (tono 0.33) bajo luz roja (tono 0.0) => tono AZULADO. Eso se logra
//      moviendo el tono ALEJANDOSE de la luz, hacia su COMPLEMENTO (0.33 -> 0.5 = cian). Es el
//      comportamiento de un filtro sustractivo real. HUE_DIRECTION = -1 reproduce ese ejemplo.
//   2. BRILLO CON TECHO: el aporte sube el valor (V) pero SATURA en un maximo => un bloque muy
//      iluminado no se lava a blanco.
//   3. El bloque EMISOR se afecta un 25% MENOS (EMITTER_DAMP = 0.75) => se distingue y no se satura.
//
// REQUISITO DURO DEL PROYECTO: con k = 0 (sin fuente) esto devuelve el color TAL CUAL => el kill-switch
// sigue siendo vanilla exacto. Los mix(..., k) son lineales en k, asi que la identidad se cumple.
//
// NOTA DE INTEGRACION: esto es la MISMA pasada que el coloreado del lightmap (roadmap §7): el lightmap
// aporta CUANTA luz hay, este modelo aporta QUE LE HACE esa luz a la textura. Comparten k.
// Este archivo NO se llama todavia desde ningun shader: se engancha con `#include "organellium_light.glsl"`
// + una llamada en el .fsh (2 lineas por shader de la familia).

// --- Perillas (constantes nombradas a proposito: se calibran mirando, no por opinion) ---
// Cuanto mueve el tono. 0 = no toca el tono (solo brillo); 1 = lo lleva entero al destino.
const float ORG_HUE_STRENGTH = 0.5;
// +1 = hacia el tono de la luz (el color de la fuente); -1 = hacia su complemento.
// SE PROBO -1 (reproducia el ejemplo "verde bajo rojo => azulado") y el resultado en juego fue
// EXTRAÑO: una antorcha NARANJA mandaba el suelo al MORADO (el complemento), reportado con capturas.
// Para una luz de color, el complemento se lee como "otro color", no como "esa luz". => +1.
const float ORG_HUE_DIRECTION = 1.0;
// Cuanto sube el brillo por unidad de k.
const float ORG_GAIN = 0.55;
// Cuanto empuja la SATURACION hacia el color de la luz. Es lo que hace VISIBLE el color en
// superficies poco saturadas (arena, piedra): un hue shift solo casi no se nota ahi.
const float ORG_SAT_PUSH = 0.7;
// TECHO del valor: no se pasa de aca, para no saturar a blanco puro. 0.98 (y no 0.92): con 0.92 el
// brillo bajaba tanto que el BLOOM perdia sus zonas mas brillantes (reportado con capturas).
const float ORG_MAX_VALUE = 0.98;
// El bloque que EMITE se afecta un 25% menos.
const float ORG_EMITTER_DAMP = 0.75;

// HSV <-> RGB (version clasica, sin ramas; GLSL 450).
vec3 org_rgb2hsv(vec3 c) {
    vec4 K = vec4(0.0, -1.0 / 3.0, 2.0 / 3.0, -1.0);
    vec4 p = mix(vec4(c.bg, K.wz), vec4(c.gb, K.xy), step(c.b, c.g));
    vec4 q = mix(vec4(p.xyw, c.r), vec4(c.r, p.yzx), step(p.x, c.r));
    float d = q.x - min(q.w, q.y);
    float e = 1.0e-10;
    return vec3(abs(q.z + (q.w - q.y) / (6.0 * d + e)), d / (q.x + e), q.x);
}

vec3 org_hsv2rgb(vec3 c) {
    vec4 K = vec4(1.0, 2.0 / 3.0, 1.0 / 3.0, 3.0);
    vec3 p = abs(fract(c.xxx + K.xyz) * 6.0 - K.www);
    return c.z * mix(K.xxx, clamp(p - K.xxx, 0.0, 1.0), c.y);
}

// Aplica la luz de una fuente al color de la textura.
//   texRgb        : color de la textura (antes de la luz)
//   lightColor    : color de la fuente (promedio de su textura)
//   k             : aporte 0..1 (ya con falloff por distancia). 0 => INERTE (vanilla exacto)
//   isEmitterBlock: true si el fragmento pertenece al BLOQUE de la fuente (no al mismo pixel)
vec3 organellium_apply_light(vec3 texRgb, vec3 lightColor, float k, bool isEmitterBlock) {
    if (k <= 0.0) {
        return texRgb;                      // inerte: identico a vanilla
    }

    // 3) el bloque emisor se afecta un 25% MENOS: se distingue y no se satura.
    if (isEmitterBlock) {
        k *= ORG_EMITTER_DAMP;
    }

    vec3 hsv = org_rgb2hsv(texRgb);
    vec3 lhsv = org_rgb2hsv(lightColor);

    // 1) HUE SHIFT por el camino CORTO del circulo (el tono es circular: 0.9 -> 0.1 son 0.2, no 0.8).
    float hueDelta = lhsv.x - hsv.x;
    hueDelta = hueDelta - floor(hueDelta + 0.5);            // envuelve a [-0.5, 0.5]
    hsv.x = fract(hsv.x + ORG_HUE_DIRECTION * hueDelta * k * ORG_HUE_STRENGTH);

    // 1b) SATURACION: se empuja hacia el color de la luz. Sin esto el coloreado se ve "muy sutil"
    // (reportado): un desplazamiento de TONO casi no se nota en superficies POCO SATURADAS (arena,
    // piedra, troncos), que es la mayoria del terreno. Empujar la saturacion es lo que hace que el
    // color de la luz SE VEA.
    hsv.y = mix(hsv.y, clamp(hsv.y + (1.0 - hsv.y) * ORG_SAT_PUSH, 0.0, 1.0), k);
    // una luz "sucia" (poca saturacion) empuja menos: no inventa color donde la fuente no lo tiene.
    hsv.y *= (0.6 + 0.4 * lhsv.y);

    // 2) BRILLO: SI se aporta, con PRESUPUESTO. La correccion de un error de diseno: el LIGHTMAP NO
    // PUEDE SABER DE UNA LUZ DINAMICA (una antorcha EN LA MANO no es un bloque => no genera luz de
    // bloque => el lightmap esta oscuro ahi). Con la autoridad 100% del lightmap, una antorcha en la
    // oscuridad NO iluminaba (reportado: "increiblemente baja"). Aca NO hay competencia: vanilla
    // aporta CERO por esta fuente. El techo evita el blanco puro.
    hsv.z = min(hsv.z + k * lhsv.z * ORG_GAIN, ORG_MAX_VALUE);

    return org_hsv2rgb(hsv);
}
