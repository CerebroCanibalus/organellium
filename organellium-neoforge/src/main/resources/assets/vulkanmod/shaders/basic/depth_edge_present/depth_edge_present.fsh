#version 450

// [DELTA v9] Resolve TAA del AA (nivel Off/Bajo/Medio/Alto del menu).
//
// POR QUE EXISTE ESTE PASS: el TAA necesita realimentar SU PROPIA SALIDA
// (history_{N+1} = resultado_N). El path VSR/VTU leia como historial un SNAPSHOT
// del render CRUDO del frame anterior => era un blend de 2 frames, no un acumulador
// (la imagen mostraba 97% el frame previo con SU jitter => temblor + dientes de
// sierra). Este pass corre en el punto PRE-MANO (antes de mano/GUI), escribe el
// ACUMULADO al color del mundo y ese mismo resultado se copia al historial.
//
// Entradas: ColorSampler (slot 0) = color CRUDO del mundo de este frame (snapshot),
//           DepthSampler (slot 1) = depth del mundo (snapshot pre-mano),
//           HistorySampler (slot 2) = ACUMULADO del frame anterior.
// Reproyeccion: identica a la del VSR/VTU (FogInvMVPMat/FogPrevMVP son camera-relative
// y YA incluyen el jitter => no se resta el delta).
// Kill-switch: DepthEdgeParams.x < 0.5 => solo copia el color.

layout(binding = 0) uniform UBO {
    // x = enable, y/z = rampa legacy (sin uso aqui), w = reservado
    vec4 DepthEdgeParams;
    // x = A, y = B (linealizacion legacy), z = debug, w = dSky
    vec4 DepthEdgeProj;
    // x = radio, y = sigma, z = strength, w = reservado (legacy, sin uso)
    vec4 DepthEdgeKernel;
    // [DELTA v9] reproyeccion (mismo par que usa el VSR/VTU)
    mat4 FogInvMVPMat;
    mat4 FogPrevMVP;
    vec3 FogCameraPos;
    vec3 FogPrevCameraPos;
};

layout(binding = 1) uniform sampler2D ColorSampler;
layout(binding = 2) uniform sampler2D DepthSampler;
layout(binding = 3) uniform sampler2D HistorySampler;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

void main() {
    vec3 current = texture(ColorSampler, texCoord).rgb;

    if (DepthEdgeParams.x < 0.5) {
        fragColor = vec4(current, 1.0);
        return;
    }

    float depth = texture(DepthSampler, texCoord).r;

    // Sin depth (cielo/fondo): no se acumula.
    if (depth >= 1.0) {
        fragColor = vec4(current, 1.0);
        return;
    }

    // Reproyeccion: posicion del mundo desde la depth, al clip del frame previo.
    vec4 ndc = vec4(texCoord.x * 2.0 - 1.0, 1.0 - texCoord.y * 2.0, depth, 1.0);
    vec4 world = FogInvMVPMat * ndc;
    if (abs(world.w) < 1.0e-6) {
        fragColor = vec4(current, 1.0);
        return;
    }

    vec3 p = world.xyz / world.w;
    vec3 prevRel = p + (FogCameraPos - FogPrevCameraPos);
    vec4 pc = FogPrevMVP * vec4(prevRel, 1.0);
    if (pc.w <= 0.0) {
        fragColor = vec4(current, 1.0);
        return;
    }

    vec2 pndc = pc.xy / pc.w;
    vec2 prevUV = vec2(pndc.x * 0.5 + 0.5, 0.5 - pndc.y * 0.5);
    if (any(lessThan(prevUV, vec2(0.0))) || any(greaterThan(prevUV, vec2(1.0)))) {
        fragColor = vec4(current, 1.0);
        return;
    }

    vec3 history = texture(HistorySampler, prevUV).rgb;

    // [DELTA v9] DEBUG: quieto, |actual - historial| debe ser ~0 si la reproyeccion
    // esta alineada. Si es alto => desalineo (y su magnitud, x10, es el error).
    if (DepthEdgeProj.z > 0.5) {
        fragColor = vec4(clamp(abs(current - history) * 10.0, 0.0, 1.0), 0.0, 0.0, 1.0);
        return;
    }

    // Peso adaptativo al movimiento (igual que el VSR/VTU): quieto acumula fuerte,
    // moviendose suelta para no dejar estela.
    float motion = length(prevUV - texCoord);
    float feedback = 0.97 * (1.0 - smoothstep(0.02, 0.12, motion));

    fragColor = vec4(mix(current, history, feedback), 1.0);
}
