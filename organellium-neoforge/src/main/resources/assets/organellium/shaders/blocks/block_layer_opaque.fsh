#version 330 core

#import <organellium:include/fog.glsl>

in vec4 v_Color; // The interpolated vertex color
in vec2 v_TexCoord; // The interpolated block texture coordinates
in float v_FragDistance; // The fragment's distance from the camera

#ifdef USE_LIGHTMAP_DEBUG
in vec4 v_LightDebugColor;
#endif

in float v_MaterialMipBias;
in float v_MaterialAlphaCutoff;

#ifdef USE_SUN_DIRECTIONAL
// Q-1: termino direccional del sol (NdotL por cara, sin sombras dinamicas).
in vec3 v_FragViewPos;
uniform vec3 u_SunDirView; // unidad AL sol en espacio de vista
uniform vec3 u_SunColor; // color del termino (hora dorada al horizonte)
uniform float u_SunStrength; // 0 = termino inerte (identico a vanilla)
// Q-1b: termino lunar - la direccion es -u_SunDirView (la luna siempre es
// opuesta al sol, identidad geometrica; sin uniform de direccion propio).
uniform vec3 u_MoonColor; // color frio y palido
uniform float u_MoonStrength; // 0 = sin termino lunar
// [DELTA] L4 (2026-10-19): luz DINAMICA render-only. xyz = posicion de la fuente en ESPACIO DE
// VISTA (relativa a la camara), w = intensidad 0..1. Con w = 0 el termino es INERTE => vanilla.
uniform vec4 u_DynLight;
uniform float u_DynLightRadius;
// [DELTA] L2 (2026-10-19): color del emisor, PROMEDIADO de su textura (EmitterColor) y normalizado
// a 1 en su canal mas fuerte: MODULA la luz, el brillo lo fija u_DynLight.w. (1,1,1) = sin tinte.
uniform vec3 u_DynLightColor;
#endif

uniform sampler2D u_BlockTex; // The block texture

uniform vec4 u_FogColor; // The color of the shader fog
uniform float u_FogStart; // The starting position of the shader fog
uniform float u_FogEnd; // The ending position of the shader fog

out vec4 fragColor; // The output fragment for the color framebuffer

void main() {
    vec4 diffuseColor = texture(u_BlockTex, v_TexCoord, v_MaterialMipBias);

#ifdef USE_FRAGMENT_DISCARD
    if (diffuseColor.a < v_MaterialAlphaCutoff) {
        discard;
    }
#endif

#ifdef USE_LIGHTMAP_DEBUG
    fragColor = v_LightDebugColor;
    return;
#endif

#ifdef USE_VANILLA_COLOR_FORMAT
    // Apply per-vertex color. AO shade is applied ahead of time on the CPU.
    diffuseColor *= v_Color;
#else
    // Apply per-vertex color
    diffuseColor.rgb *= v_Color.rgb;

    // Apply ambient occlusion "shade"
    diffuseColor.rgb *= v_Color.a;
#endif

#ifdef USE_SUN_DIRECTIONAL
    // Q-1: termino direccional del sol por cara - NdotL con normal geometrica
    // (dFdx/dFdy del punto en vista), orientada a camara = independiente del
    // winding. Piso 0.35: ninguna cara queda mas oscura que el look legible de
    // vanilla. De noche/horizonte u_SunStrength = 0 -> bloque inerte.
    if (u_SunStrength > 0.0) {
        vec3 n = normalize(cross(dFdx(v_FragViewPos), dFdy(v_FragViewPos)));
        vec3 toCam = normalize(-v_FragViewPos);
        if (dot(n, toCam) < 0.0) {
            n = -n;
        }
        float ndotl = max(dot(n, u_SunDirView), 0.0);
        float term = mix(0.35, 1.0, ndotl);
        // Se aplica a diffuseColor ANTES del fog (la niega por encima).
        diffuseColor.rgb *= mix(vec3(1.0), u_SunColor * term, u_SunStrength);
    }

    // Q-1b: termino lunar - misma matematica con la direccion OPUESTA al sol y
    // fuerza/color propios (debil y frio). Las ramas sol/luna son excluyentes
    // por construccion (elevaciones opuestas: solo una puede ser > 0).
    if (u_MoonStrength > 0.0) {
        vec3 n = normalize(cross(dFdx(v_FragViewPos), dFdy(v_FragViewPos)));
        vec3 toCam = normalize(-v_FragViewPos);
        if (dot(n, toCam) < 0.0) {
            n = -n;
        }
        float ndotl = max(dot(n, -u_SunDirView), 0.0);
        float term = mix(0.35, 1.0, ndotl);
        diffuseColor.rgb *= mix(vec3(1.0), u_MoonColor * term, u_MoonStrength);
    }

    // [DELTA] L4 (2026-10-19): aporte de la luz DINAMICA (la fuente en la mano). Falloff lineal
    // hasta el radio y suma HACIA EL BLANCO (screen-ish): ilumina sin borrar la textura del bloque
    // y sin volverse un neón. INERTE con u_DynLight.w = 0 => con el flag apagado es vanilla exacto.
    if (u_DynLight.w > 0.0) {
        float dynDist = length(v_FragViewPos - u_DynLight.xyz);
        float dynAtt = max(0.0, 1.0 - dynDist / u_DynLightRadius);
        // Caida CUADRATICA (mas parecida al decaimiento real y sin lavar la escena a blanco).
        dynAtt *= dynAtt;
        float dynK = dynAtt * u_DynLight.w;
        // Luminancia de la luz: normalizarla hace que su color aporte TINTE y no brillo (una luz
        // blanquecina como la prismarina tine casi nada, que es lo correcto).
        float dynLum = max(dot(u_DynLightColor, vec3(0.2126, 0.7152, 0.0722)), 0.35);
        vec3 dynTint = u_DynLightColor / dynLum;
        // 1) tinte SUAVE: la luz colorea la superficie, no la pinta.
        diffuseColor.rgb *= mix(vec3(1.0), dynTint, clamp(dynK * 0.35, 0.0, 1.0));
        // 2) brillo ADITIVO con el color de la luz. Aditivo y NO screen: sumar una cantidad fija
        // satura mucho menos que llenar el hueco hasta el blanco (eso era lo que lavaba las
        // texturas), y a diferencia del multiplicativo SI levanta un suelo oscuro (de noche el
        // pasto vale ~0.05: multiplicarlo por 1.9 lo deja negro igual).
        // La INTENSIDAD ya trae la ganancia configurable => se ajusta por -D sin recompilar.
        diffuseColor.rgb += dynK * dynTint;
    }
#endif

    fragColor = _linearFog(diffuseColor, v_FragDistance, u_FogColor, u_FogStart, u_FogEnd);
}