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
// NO CONFUNDIR: `notGamma(x) = 1-(1-x)^4` es la curva de la OPCION DE GAMMA (LightTexture:152), no la ley.
// Llamar `notGamma` a `x/(4-3x)` fue el error de origen. (o_-)

#ifndef ORG_LEY_GLSL
#define ORG_LEY_GLSL

#define ORG_LEY_NIVEL_MAX 15
#define ORG_LEY_GANANCIA 1.5
#define ORG_LEY_DESATURACION 0.04
#define ORG_LEY_GRIS 0.75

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

/**
 * LA COMPOSICION de un vertice. `occlusion` es lo unico nuestro: entra SOLO en el termino de bloque y
 * ANTES del ambar (una antorcha tenue sigue siendo naranja). (o_-)
 */
vec3 orgLuzDeNiveles(int nivelBloque, int nivelCielo, float ambiente, float skyDarken, bool rayo,
        float occlusion) {
    float f9 = orgBrilloDeNivel(nivelBloque, ambiente) * ORG_LEY_GANANCIA * clamp(occlusion, 0.0, 1.0);
    float sol = rayo ? 1.0 : (skyDarken * 0.95 + 0.05);
    float f8 = orgBrilloDeNivel(nivelCielo, ambiente) * sol;
    return orgAcabado(orgBloqueAmbar(f9) + orgCieloColor(skyDarken, f8));
}

#endif
