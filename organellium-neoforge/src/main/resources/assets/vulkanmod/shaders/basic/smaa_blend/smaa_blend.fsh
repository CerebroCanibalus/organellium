#version 450

// [DELTA 2026-10-14] HQAA - PASE 3: MEZCLA DE VECINDARIO (SMAA).
// Port fiel de HQAALNeighborhoodBlendingPS (HQAALite.fx:1474-1520).
//
// Lee el color (el resultado del FXAA en la cadena de HQAA) + los pesos del pase 2, y mezcla
// a lo largo de la direccion del borde con los pesos. Es el pase que "cierra" el SMAA.
//
// `offset` (del VS de HQAA, linea 1351) = texcoord + (1,0,0,1)*rcp => xy = vecino derecho,
// zw = vecino inferior. Sin HDR: decode/encode son identidad (se omiten).

layout(binding = 0) uniform UBO {
    // x = 1/width, y = 1/height, z = enable, w = reserved
    vec4 DepthEdgeParams;
    // x = noiseControl (0..100; 0 = sin control => resultAA puro), y/z/w = reservados
    vec4 DepthEdgeKernel;
};

layout(binding = 1) uniform sampler2D ColorSampler;   // color (salida del FXAA)
layout(binding = 2) uniform sampler2D WeightsSampler; // pesos del pase 2

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

const vec3 LUMA_REF = vec3(0.2126, 0.7152, 0.0722);

void main() {
    vec3 resultAA = texture(ColorSampler, texCoord).rgb;

    if (DepthEdgeParams.z < 0.5) {
        fragColor = vec4(resultAA, 1.0);
        return;
    }

    vec2 rcp = vec2(DepthEdgeParams.x, DepthEdgeParams.y);
    float noiseControl = DepthEdgeKernel.x / 100.0;

    vec2 uvRight = texCoord + vec2(rcp.x, 0.0);
    vec2 uvDown = texCoord + vec2(0.0, rcp.y);

    vec4 m = vec4(
            texture(WeightsSampler, uvRight).a,
            texture(WeightsSampler, uvDown).g,
            texture(WeightsSampler, texCoord).z,
            texture(WeightsSampler, texCoord).x);

    if (m.x != 0.0 || m.y != 0.0 || m.z != 0.0 || m.w != 0.0) {
        vec3 original = resultAA;
        float lPre = dot(resultAA, LUMA_REF);

        float maxWeight = max(m.x + m.z, m.y + m.w);
        float minWeight = min(m.x + m.z, m.y + m.w);
        float maxRatio = maxWeight / max(minWeight + maxWeight, 1.0e-9);
        float minRatio = minWeight / max(minWeight + maxWeight, 1.0e-9);
        bool horiz = (m.x + m.z) > (m.y + m.w);

        // HQAAMovc por componente: blendingOffset = los pesos enmascarados por la orientacion.
        vec4 blendingOffset = vec4(
                horiz ? m.x : 0.0,
                horiz ? 0.0 : m.y,
                horiz ? m.z : 0.0,
                horiz ? 0.0 : m.w);

        vec2 blendingWeight = horiz ? m.xz : m.yw;
        blendingWeight /= max(dot(blendingWeight, vec2(1.0)), 1.0e-9);

        vec4 blendingCoord = blendingOffset * vec4(rcp.x, rcp.y, -rcp.x, -rcp.y) + texCoord.xyxy;
        resultAA = maxRatio * blendingWeight.x * texture(ColorSampler, blendingCoord.xy).rgb;
        resultAA += maxRatio * blendingWeight.y * texture(ColorSampler, blendingCoord.zw).rgb;

        if (minRatio != 0.0) {
            // Misma logica con la orientacion INVERTIDA.
            blendingOffset = vec4(
                    horiz ? 0.0 : m.x,
                    horiz ? m.y : 0.0,
                    horiz ? 0.0 : m.z,
                    horiz ? m.w : 0.0);

            blendingWeight = horiz ? m.yw : m.xz;
            blendingWeight /= max(dot(blendingWeight, vec2(1.0)), 1.0e-9);

            blendingCoord = blendingOffset * vec4(rcp.x, rcp.y, -rcp.x, -rcp.y) + texCoord.xyxy;
            resultAA += minRatio * blendingWeight.x * texture(ColorSampler, blendingCoord.xy).rgb;
            resultAA += minRatio * blendingWeight.y * texture(ColorSampler, blendingCoord.zw).rgb;
        }

        float lPost = dot(resultAA, LUMA_REF);
        float resultingDelta = clamp(1.0 - abs(lPost - lPre) * noiseControl, 0.0, 1.0);
        resultAA = mix(original, resultAA, resultingDelta);
    }

    fragColor = vec4(resultAA, 1.0);
}
