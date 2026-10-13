#version 450

// [DELTA] DepthEdgeAA (2026-10-12): present fullscreen guiado por profundidad.
// Muestrea el color del mundo (binding 1) y la DEPTH RESUELTA 1x (binding 2,
// D32_SFLOAT, ya transicionada a SHADER_READ_ONLY por DefaultMainPass) y aplica
// suavizado SOLO en bordes geometricos: mascara de borde + blend A LO LARGO de la
// costura (tangente = perpendicular al gradiente de depth). Con enable=0 (flag
// OFF) el shader solo copia el color: costo cero y salida identica al blit.
//
// Medida de borde: ratio = |segunda diferencia| / (|gradiente| + floor).
//   - Superficie lisa (plano en vision rasante incluido): lap ~ 0 => ratio ~ 0.
//   - Step geometrico (seam de bloques): |lap| ~ |grad| => ratio ~ 1.
//   - Adimensional => el umbral NO depende de la distancia (sin near/far).
//   - floor ~ 33 ULP de D32 en [0.5,1]: la precision del depth no levanta mascara.
// Sky guard sobre el centro Y los 4 vecinos: el horizonte lo maneja el MSAA, aqui
// no se mezcla con el fondo (halo).

layout(binding = 0) uniform UBO {
    // x = enable, y = t0, z = t1, w = noise floor (std140: un solo vec4)
    vec4 DepthEdgeParams;
};

layout(binding = 1) uniform sampler2D ColorSampler;
layout(binding = 2) uniform sampler2D DepthSampler;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

const float SKY_DEPTH = 0.9999999;

float depthAt(ivec2 p, ivec2 maxP) {
    return texelFetch(DepthSampler, clamp(p, ivec2(0), maxP), 0).r;
}

void main() {
    vec3 center = texture(ColorSampler, texCoord).rgb;

    if (DepthEdgeParams.x < 0.5) {
        fragColor = vec4(center, 1.0);
        return;
    }

    ivec2 size = textureSize(DepthSampler, 0);
    ivec2 maxP = size - ivec2(1);
    ivec2 p = clamp(ivec2(floor(texCoord * vec2(size))), ivec2(0), maxP);

    float d0 = depthAt(p, maxP);
    float dL = depthAt(p + ivec2(-1, 0), maxP);
    float dR = depthAt(p + ivec2(1, 0), maxP);
    float dU = depthAt(p + ivec2(0, -1), maxP);
    float dD = depthAt(p + ivec2(0, 1), maxP);

    if (d0 >= SKY_DEPTH || dL >= SKY_DEPTH || dR >= SKY_DEPTH
            || dU >= SKY_DEPTH || dD >= SKY_DEPTH) {
        fragColor = vec4(center, 1.0);
        return;
    }

    vec2 grad = vec2(dR - dL, dD - dU);
    float lap = max(abs(dL + dR - 2.0 * d0), abs(dU + dD - 2.0 * d0));
    float ratio = lap / (length(grad) + DepthEdgeParams.w);
    float mask = smoothstep(DepthEdgeParams.y, DepthEdgeParams.z, ratio);

    // grad ~ 0 con lap ~ 0 da ratio ~ 0 (mask ya 0); el guard cubre el caso de
    // un pixel aislado (vecinos iguales entre si y distintos al centro).
    if (mask <= 0.0 || dot(grad, grad) < 1.0e-16) {
        fragColor = vec4(center, 1.0);
        return;
    }

    // Tangente al borde: perpendicular al gradiente. Los taps son simetricos
    // (+/-) => el signo/orientacion del gradiente no importa. En UV: el paso de
    // un pixel del COLOR (misma resolucion que la depth: ambas del target offscreen).
    vec2 texel = 1.0 / vec2(size);
    vec2 stepUv = normalize(vec2(-grad.y, grad.x)) * texel;

    vec2 uv = texCoord;
    vec3 avg = vec3(0.0);
    avg += texture(ColorSampler, clamp(uv + stepUv, vec2(0.0), vec2(1.0))).rgb;
    avg += texture(ColorSampler, clamp(uv - stepUv, vec2(0.0), vec2(1.0))).rgb;
    avg += texture(ColorSampler, clamp(uv + 2.0 * stepUv, vec2(0.0), vec2(1.0))).rgb;
    avg += texture(ColorSampler, clamp(uv - 2.0 * stepUv, vec2(0.0), vec2(1.0))).rgb;
    avg *= 0.25;

    fragColor = vec4(mix(center, avg, mask), 1.0);
}
