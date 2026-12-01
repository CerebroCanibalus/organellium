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
// NOTA DE INTEGRACION: esto es la MISMA pasada que el coloreado del lightmap (roadmap sec 7): el lightmap
// aporta CUANTA luz hay, este modelo aporta QUE LE HACE esa luz a la textura. Comparten k.
// Este archivo NO se llama todavia desde ningun shader: se engancha con `#include "organellium_light.glsl"`
// + una llamada en el .fsh (2 lineas por shader de la familia).

// --- Perillas (constantes nombradas a proposito: se calibran mirando, no por opinion) ---
// Cuanto mueve el tono. 0 = no toca el tono (solo brillo); 1 = lo lleva entero al destino.
const float ORG_HUE_STRENGTH = 0.5;
// +1 = hacia el tono de la luz (el color de la fuente); -1 = hacia su complemento.
// SE PROBO -1 (reproducia el ejemplo "verde bajo rojo => azulado") y el resultado en juego fue
// EXTRANO: una antorcha NARANJA mandaba el suelo al MORADO (el complemento), reportado con capturas.
// Para una luz de color, el complemento se lee como "otro color", no como "esa luz". => +1.
const float ORG_HUE_DIRECTION = 1.0;
// Cuanto sube el brillo por unidad de k.
const float ORG_GAIN = 0.55;

// [DELTA] 2026-10-19: PISO del valor de la fuente. El brillo NO puede multiplicarse por el VALOR de la
// textura de la fuente: medido, una crying obsidian (textura OSCURA) tiene lhsv.z ~0.3 => el aporte
// quedaba a un tercio y NO se veia nada de azul. Que la textura de la fuente sea oscura significa que
// SU COLOR es oscuro, no que ilumine menos: la intensidad ya la lleva `k` (sale de la emision del
// bloque). => se usa el valor del color, pero nunca por debajo de este piso.
const float ORG_SRC_MIN_VALUE = 0.55;
// Cuanto empuja la SATURACION hacia el color de la luz. Es lo que hace VISIBLE el color en
// superficies poco saturadas (arena, piedra): un hue shift solo casi no se nota ahi.
const float ORG_SAT_PUSH = 0.15;
// TECHO del valor: no se pasa de aca, para no saturar a blanco puro. 0.98 (y no 0.92): con 0.92 el
// brillo bajaba tanto que el BLOOM perdia sus zonas mas brillantes (reportado con capturas).
const float ORG_MAX_VALUE = 0.98;
// El bloque que EMITE se afecta un 25% menos.
//
// [DELTA] 2026-10-19: RETIRADO (1.0 = sin efecto). Era uno de los 3 pedidos originales, y con una
// fuente que ES UN BLOQUE (antorcha colocada) tiene sentido: "el bloque emisor" significa algo.
// Pero desde L3 la fuente puede ser un MOB o un ITEM -- que no son bloques => el test
// `floor(worldPos) == floor(src.xyz)` amortiguaba el BLOQUE DE DEBAJO del mob, y eso se ve como un
// CUADRADO de luz distinta en el suelo, desde ciertos angulos. Reportado con captura y localizado:
// terrain.fsh:142. Con fuentes que no son bloques el termino es ARBITRARIO, no un detalle de estilo.
// Se deja la constante (y no se borra el bloque en 19 shaders) porque es el kill-switch de una linea:
// volver a 0.75 lo reactiva si algun dia se distingue el TIPO de fuente (bloque vs entidad).
const float ORG_EMITTER_DAMP = 1.0;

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

    // 1b) SATURACION: empuje SUAVE (0.15, no 0.7). Con 0.7 los colores quedaban SOBRESATURADOS y se
    // leian como otro color (una antorcha naranja daba MORADO) -- reportado como "intensifica los
    // colores a mala manera". El color tiene que VENIR DEL TONO, no de inflar la saturacion.
    hsv.y = mix(hsv.y, clamp(hsv.y + (1.0 - hsv.y) * ORG_SAT_PUSH, 0.0, 1.0), k);
    // una luz "sucia" (poca saturacion) empuja menos: no inventa color donde la fuente no lo tiene.
    //
    // [DELTA] C2-fix (2026-10-19): ESTA LINEA ESTABA SIN `k` Y DESATURABA EL MUNDO ENTERO.
    //
    // MEDIDO con captura del General ("los bloques de colores salen muy desaturados... la misma niebla
    // gris podria estar causando la desaturacion"): era INCONDICIONAL, asi que un pixel con k = 0,01 y
    // una fuente blanquecina (lhsv.y ~ 0) ya bajaba su saturacion un 40% -- y como el termino dinamico
    // cubria TODA la escena (los emisores colocados entraban DOS VECES: por el campo y por aca, ver el
    // fix en DynLightSource), la desaturacion era global. Con `mix(..., k)` el efecto es proporcional
    // al aporte: donde no hay luz, el color de la textura queda INTACTO.
    hsv.y = mix(hsv.y, hsv.y * (0.6 + 0.4 * lhsv.y), k);

    // 2) BRILLO: SI se aporta, con PRESUPUESTO. La correccion de un error de diseno: el LIGHTMAP NO
    // PUEDE SABER DE UNA LUZ DINAMICA (una antorcha EN LA MANO no es un bloque => no genera luz de
    // bloque => el lightmap esta oscuro ahi). Con la autoridad 100% del lightmap, una antorcha en la
    // oscuridad NO iluminaba (reportado: "increiblemente baja"). Aca NO hay competencia: vanilla
    // aporta CERO por esta fuente. El techo evita el blanco puro.
    float srcValue = max(lhsv.z, ORG_SRC_MIN_VALUE);
    hsv.z = min(hsv.z + k * srcValue * ORG_GAIN, ORG_MAX_VALUE);

    return org_hsv2rgb(hsv);
}

// [DELTA] L4 (2026-10-19): CROSSFADE RETIRADO. Estuvo aca y se saco a proposito.
//
// Hacia mix(vanillaRgb, ourLit, w) para que nuestra luz reemplazara a la de vanilla. Era un WORKAROUND
// contra la DOBLE CUENTA: una antorcha colocada ya esta en el nivel de bloque de vanilla Y ADEMAS es una
// de nuestras fuentes. El General lo identifico como error de diseno y tenia razon.
//
// LA SOLUCION DE VERDAD es del otro lado: si el lightmap es NUESTRO (OrganelliumLightmap), elegimos
// CUANTO pesa el nivel de bloque (BLOCK_WEIGHT). Con el peso bajo, el nivel de vanilla queda de FONDO y
// la luz real la dan nuestras fuentes, que si tienen color. => el modelo se aplica DIRECTO, sin cruce.
//
// Se conserva esta lapida en vez de borrar el archivo en silencio: la proxima persona que piense
// "hagamos un blend" tiene que ver que ya se hizo y por que no funciono.
// [DELTA] (2026-11-14) EL SOMBREADO POR CARA DE LOS MODELOS, SIN EL ATRIBUTO `Normal`.
//
// EL DEFECTO (medido con captura: una oveja junto a un glowstone encima sale como un bloque GRIS
// UNIFORME; la cara de arriba, los costados y la cabeza, el mismo brillo): los shaders de entidad ya
// hacian NdotL por cara, pero con `minecraft_mix_light(Light0, Light1, Normal, Color)` y en este
// backend el atributo `Normal` NO llega (VulkanMod no lo declara en el formato de vertice de las
// entidades) => llega (0,0,0) => `dot = 0` => factor CONSTANTE 0.4. De ahi el modelo plano.
//
// LA CURA, sin tocar los 17 pipelines: el normal de la CARA se saca POR PIXEL con las derivadas de la
// posicion (que ya viene relativa a la camara como `v_FragViewPos`). `cross(dFdx, dFdy)` es constante
// dentro de un triangulo => es exactamente sombreado FACETEADO, que es lo que se quiere. Cuesta 2
// derivadas y un cross: nada.
//
// LA CURVA es la de vanilla para los BLOQUES (`Direction.getShade`): arriba 1.0, abajo 0.5, norte/sur
// 0.8, este/oeste 0.6. Sin sol y sin sombras: el modelo se lee por sus caras y ya.
//
// OJO: `linear_fog` va DESPUES => la niebla no se sombrea (es un efecto de pantalla). (o_O)
vec3 orgFaceShade(vec3 camRelPos) {
    vec3 n = normalize(cross(dFdx(camRelPos), dFdy(camRelPos)));
    vec3 a = abs(n);
    float s;
    if (a.y >= a.x && a.y >= a.z) {
        s = (n.y >= 0.0) ? 1.0 : 0.55;   // arriba / abajo
    } else if (a.z >= a.x) {
        s = 0.82;                        // norte / sur
    } else {
        s = 0.66;                        // este / oeste
    }
    return vec3(s);
}