// [DELTA] LUMINA 2.0 (2026-11-18) - LA LEY EN GLSL: el espejo de `lib/Ley.java`, y la UNICA copia del shader.
//
// POR QUE EXISTE: la ley estaba en TRES sitios (PaseLuz, `organellium_field.glsl` y la tabla del horneado) y
// cada desajuste ha costado una noche. Ahora la referencia es `Ley.java` (probada) y esto es su espejo, con
// `LeyGlslTest` fijando las constantes: si alguien cambia una, el test se pone rojo.
//
// FUENTE: build/_extract/net/minecraft/client/renderer/LightTexture.java
//   getBrightness  : lerp(ambiente, f/(4-3f), 1)   con f = nivel/15
//   luz de bloque  : f7 = flicker + 1.5 ; (f9, f9*((f9*0.6+0.4)*0.6+0.4), f9*(f9*f9*0.6+0.4))   <- AMBAR
//   cielo          : lerp((f,f,1),(1,1,1),0.35) * f8   con f = skyDarken
//   acabado        : dos lerp a (0.75) de 0.04 y clamp
//
// NO CONFUNDIR: `notGamma(x) = 1-(1-x)^4` es la curva de la OPCION DE BRILLO (LightTexture:152) y NO la
// de `getBrightness`. Llamar `notGamma` a `x/(4-3x)` fue el error de origen.
//
// [DELTA] LUMINA 2.0 (2026-11-18) **PERO LA OPCION DE BRILLO SI ES PARTE DEL TEXEL, Y OLVIDARLA COSTO UN
// FACTOR 3.** Aqui se decia "notGamma es la opcion de gamma, no la ley" y se dejaba fuera de la
// composicion. Medido en la escena `sala` con la GI APAGADA (globo de una antorcha de nivel 14 en 11x11):
// a 10 bloques de la antorcha vanilla renderiza **0,408** de luma y nuestro campo daba **0,139** -2,9x
// menos- => el charco MORIA a 4-5 bloques en vez de 14 y la sala entera salia a 0,099. El "la GI es
// demasiado fuerte" (+350 %) era la GI TAPANDO esto. La ley tiene que acabar en el MISMO bit que el
// lightmap, y el lightmap acaba aqui (`LightTexture:151-155`):
//     f14 = opcion de brillo (0 = Moody, 0.5 = el DEFAULT, 1 = Bright)
//     c   = lerp(c, notGamma(c), max(0, f14))
//     c   = lerp(c, (0.75), 0.04) ; clamp
// El default 0.5 queda como CONSTANTE (no hay uniform libre y anadir uno obliga a tocar 14 pipelines);
// es la unica pieza de la ley que no sigue al jugador, y esta escrito. (x_x)

#ifndef ORG_LEY_GLSL
#define ORG_LEY_GLSL

#define ORG_LEY_NIVEL_MAX 15
#define ORG_LEY_GANANCIA 1.5
#define ORG_LEY_DESATURACION 0.04
#define ORG_LEY_GRIS 0.75
/** La OPCION DE BRILLO del jugador (LightTexture:151). 0,5 es el DEFAULT del juego. (o_-) */
#define ORG_LEY_BRILLO 0.5
/* El suelo del acabado, o sea el valor del texel con CERO luz: 0,0995 (25/255). Es lo que vanilla deja
 * en el sitio mas oscuro del mundo, y `LeyGlslTest` comprueba que este numero es el que da
 * `Ley.sueloAcabado()`. (Los dos pasos a gris solos dan 0,0588; la opcion de brillo lo sube a 0,0995.) */
#define ORG_LEY_SUELO 0.0995

// [DELTA] LUMINA (2026-12-01) **LA BANDA DEL DUENO: EL TRASPASO A VANILLA SE REPARTE EN 3 BLOQUES.**
//
// QUE ERA: `fld.a >= 0.5` en los 13 shaders que componen luz. `fld.a` es el NIVEL del horneado (el
// alfa = nivel/15, marcado ANTES del march de oclusion) multiplicado por el `fade` del borde, asi que
// 0,5 es **nivel 7,5**: la propiedad de la luz de bloque cambiaba de dueno a SEIS bloques del emisor,
// en plena rampa del charco y con las dos leyes en valores DISTINTOS.
//
// POR QUE ESTABA MAL (MEDIDO en la foto `planicie` `lagK-plan8-fabrica`): el perfil radial de un pozo
// de antorcha cae 78 de luma en r=7 (NUESTRO, nivel 7) y 42 en r=8 (VANILLA, nivel 6): **35 de luma en
// UN bloque**, y a partir de ahi el pozo se acaba. Reporte del General: "necesitan mucha mas
// difuminacion de los bordes, practicamente puedes contar los bloques sobre los que iluminan".
//
// QUE HACE AHORA: en vez de un corte seco, una BANDA de 3 bloques (`ORG_DUENO_BANDA` = nivel 3) donde
// el aporte de bloque es la mezcla CONVEXA de las dos leyes. Convexo es la clave: `mix(suyo, nuestro,
// t)` nunca da mas luz que la mayor de las dos, asi que NO es la suma que R2 quito (la vieja
// `suyo*(1-autoridad) + propio` sumaba `propio` encima porque no llevaba coeficiente). Y las dos leyes
// son la MISMA cantidad -la irradiancia de bloque de vanilla-, asi que interpolarlas no inventa luz:
// solo reparte el traspaso.
//
// FUERA DE LA BANDA NO CAMBIA NADA: con cobertura >= 0,2 (nivel 3) el peso es 1 y manda LUMINA entera
// (su color, su oclusion, su sombra de entidades) sin una gota de vanilla; con cobertura 0 el peso es
// 0 y manda la luz de BLOQUE DE VANILLA tal cual, que es lo que evita los agujeros negros mientras el
// horneado alcanza (contrato de R2).
//
// POR QUE EN EL NIVEL Y NO EN LA ENERGIA: el nivel es lo unico que las dos leyes comparten numero a
// numero; el brillo ya pasa por curvas distintas (nosotros restamos el suelo, vanilla lo lleva dentro).
// Gate: `AutoridadContinuaTest` (convexidad, banda monotona y que en la banda no quede autoridad
// partida) y `LeyTest` (los 13 shaders usan la MISMA banda). (o_-)
#define ORG_DUENO_BANDA 0.20

/**
 * El peso de NUESTRA ley en la composicion de la luz de bloque: 1 dentro del alcance (manda LUMINA),
 * 0 fuera (manda vanilla) y una rampa de 3 bloques en el ultimo tramo. (o_-)
 */
float orgPesoDueno(float cobertura) {
    return smoothstep(0.0, ORG_DUENO_BANDA, clamp(cobertura, 0.0, 1.0));
}

/** La curva de nivel de vanilla: f/(4-3f). Se aplica al nivel NORMALIZADO (0..1). (o_-) */
float orgCurvaNivel(float x) {
    float f = clamp(x, 0.0, 1.0);
    return f / (4.0 - 3.0 * f);
}

/** LightTexture.getBrightness: lerp(ambiente, orgCurvaNivel(nivel/15), 1). (o_-) */
float orgBrilloDeNivel(int nivel, float ambiente) {
    int n = clamp(nivel, 0, ORG_LEY_NIVEL_MAX);
    float a = clamp(ambiente, 0.0, 1.0);
    return a + orgCurvaNivel(float(n) / float(ORG_LEY_NIVEL_MAX)) * (1.0 - a);
}

/** EL AMBAR de vanilla: la luz de bloque NO es blanca. (o_-) */
vec3 orgBloqueAmbar(float f9) {
    float v = max(f9, 0.0);
    return vec3(v, v * ((v * 0.6 + 0.4) * 0.6 + 0.4), v * (v * v * 0.6 + 0.4));
}

/** El color del cielo, azulado cuando no es pleno dia. (o_-) */
vec3 orgCieloColor(float skyDarken, float f8) {
    float f = clamp(skyDarken, 0.0, 1.0);
    float v = f + 0.35 * (1.0 - f);
    return vec3(v * f8, v * f8, f8);
}

/** Los dos pasos a gris y el clamp: el acabado de vanilla, que deja el negro en 0,0588. (o_-) */
vec3 orgAcabado(vec3 c) {
    vec3 g = vec3(ORG_LEY_GRIS);
    c = mix(c, g, ORG_LEY_DESATURACION);
    c = clamp(c, 0.0, 1.0);
    c = mix(c, g, ORG_LEY_DESATURACION);
    return clamp(c, 0.0, 1.0);
}

/** `notGamma(x) = 1-(1-x)^4` (LightTexture:175): la curva de la opcion de BRILLO. (o_-) */
float orgNoGamma(float x) {
    float f = 1.0 - clamp(x, 0.0, 1.0);
    return 1.0 - f * f * f * f;
}

/**
 * El acabado COMPLETO de un canal, EN EL ORDEN DE VANILLA (`LightTexture:124`, `:148`, `:152`, `:154`):
 *
 * <pre>
 *   c = lerp(c, 0.75, 0.04)      // :124
 *   c = clamp(c)                 // :148
 *   c = lerp(c, notGamma(c), b)  // :152 (la opcion de brillo)
 *   c = lerp(c, 0.75, 0.04)      // :154
 *   c = clamp(c)                 // :155
 * </pre>
 *
 * <p><b>EL ORDEN NO ES UN DETALLE</b>: la opcion de brillo va ENTRE los dos pasos a gris, no despues.
 * Ponerla al final da 0,1371 de suelo en vez de 0,0995 y un 3 % de mas en los niveles medios; se
 * comprobo contra la fuente antes de fijar el numero. (o_-)</p>
 */
float orgAcabadoCanal(float x) {
    float c = clamp(x, 0.0, 1.0);
    c = c + (ORG_LEY_GRIS - c) * ORG_LEY_DESATURACION;
    c = clamp(c, 0.0, 1.0);
    c = mix(c, orgNoGamma(c), ORG_LEY_BRILLO);
    c = c + (ORG_LEY_GRIS - c) * ORG_LEY_DESATURACION;
    return clamp(c, 0.0, 1.0);
}

/** `orgAcabado` + la opcion de brillo: el acabado del TEXEL, que es lo que se ve. (o_-) */
vec3 orgAcabadoBrillo(vec3 c) {
    return vec3(orgAcabadoCanal(c.r), orgAcabadoCanal(c.g), orgAcabadoCanal(c.b));
}

/**
 * LA COMPOSICION de un vertice. `occlusion` es lo unico nuestro: entra SOLO en el termino de bloque y
 * ANTES del ambar (una antorcha tenue sigue siendo naranja). (o_-)
 */
vec3 orgLuzDeNiveles(int nivelBloque, int nivelCielo, float ambiente, float skyDarken, bool rayo,
        float occlusion) {
    float f9 = orgBrilloDeNivel(nivelBloque, ambiente) * ORG_LEY_GANANCIA * clamp(occlusion, 0.0, 1.0);
    float sol = rayo ? 1.0 : (skyDarken * 0.95 + 0.05);
    float f8 = orgBrilloDeNivel(nivelCielo, ambiente) * sol;
    return orgAcabadoBrillo(orgBloqueAmbar(f9) + orgCieloColor(skyDarken, f8));
}

#endif
