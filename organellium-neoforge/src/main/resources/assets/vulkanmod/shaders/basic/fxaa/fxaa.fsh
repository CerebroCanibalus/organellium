#version 450

// [DELTA 2026-10-14] FXAA 3.11 (Timothy Lottes, NVIDIA 2010-2011) - tier BAJO de la escalera.
//
// PORT FIEL del bloque real de HQAA / lordbean (HQAALite.fx, funcion HQAALFXPS, lineas
// 1530-1671). Ese bloque ES FXAA 3.11 con DOS MEJORAS propias de HQAA sobre el stock:
//   (a) REFERENCIA DE LUMA POR CANAL DOMINANTE: en vez del verde fijo (FXAA_GREEN_AS_LUMA),
//       se elige el eje rojo/verde/azul segun el canal mas alto del pixel => detecta bordes
//       tambien en escenas dominadas por rojo o azul (medido como mas robusto).
//   (b) SPANS DIAGONALES: el FXAA 3.11 stock solo busca a lo largo de H/V; aca tambien se
//       detecta y recorre la diagonal (los "dientes" de la escalera voxel son diagonales).
// El UMBRAL DE BORDE llega por uniforme (en HQAA lo escribe el pase de SMAA en el alfa de la
// textura de datos; aca la escalera usa FXAA solo, asi que viene del menu).
//
// CREDITOS: FXAA 3.11 (C) 2010,2011 NVIDIA (redistribuible con el aviso); adaptaciones de
// lordbean (MIT). Implementado por nosotros, no copiado: el original es HLSL de ReShade
// (ReShadeUI.fxh, HQAAMovc, HQAAL_Tex2D) y no compila como GLSL.
//
// OJO (alcance): FXAA es ESPACIAL. Corrige bordes detectados por luma; NO arregla el
// aliasing de TEXTURAS (hojas, terreno lejano). Eso lo hacen TAA (Bajo) y MSAA (Alta/Muy alta).

layout(binding = 0) uniform UBO {
    // [DELTA] Reusa los NOMBRES del UBO del AA (DepthEdgeParams/DepthEdgeKernel) para no
    // duplicar la plomeria de buffers/uniforms: los caminos del AA son EXCLUYENTES por frame,
    // asi que reescribir el buffer es seguro (mismo criterio que depth_edge_present vs
    // msaa_select). Los escribe DepthEdgeUniforms.updateFxaa().
    // x = 1/width, y = 1/height, z = enable (0 = copia), w = edgeThreshold
    vec4 DepthEdgeParams;
    // x = blend (fuerza del offset, 0..1), y = quality (iteraciones del span search),
    // z = texelScale (escala del paso de busqueda), w = noiseControl (0..1)
    vec4 DepthEdgeKernel;
    // [DELTA 2026-10-14] x = 1 => usar el ALFA del mapa de SMAA como umbral (la fusion de
    // HQAA). Con 0 se usa DepthEdgeParams.w (FXAA puro, tier Media).
    vec4 FxaaFlags;
};

layout(binding = 1) uniform sampler2D ColorSampler;
// [DELTA 2026-10-14] binding 2 = slot 1 = mapa de bordes de SMAA (pase 1 de HQAA). En el
// camino FXAA-solo queda en la textura blanca => el flag lo desactiva.
layout(binding = 2) uniform sampler2D EdgeMapSampler;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// NOTA: NO definir un helper `max3(float,float,float)`: choca con los overloads con precision
// qualifier del builtin `max` de GLSL (error real de compilacion: "overloaded functions must
// have the same parameter precision qualifiers for argument 1/2/3"). Se usa inline.

void main() {
    vec3 original = texture(ColorSampler, texCoord).rgb;

    // Kill-switch: sin AA, copia.
    if (DepthEdgeParams.z < 0.5) {
        fragColor = vec4(original, 1.0);
        return;
    }

    vec2 rcp = vec2(DepthEdgeParams.x, DepthEdgeParams.y);
    float edgeThreshold = DepthEdgeParams.w;

    // [DELTA 2026-10-14] LA FUSION DE HQAA (HQAALFXPS, HQAALite.fx:1535-1536): si el pase de
    // deteccion de SMAA dejo su mapa en el slot 1, el UMBRAL del FXAA sale del ALFA de ese
    // mapa (= el umbral adaptativo que calculo SMAA) en vez del uniforme. Eso es lo que hace a
    // HQAA "HQAA": el detector de SMAA (robusto, por patrones) maneja la puerta del FXAA =>
    // casi no hay falsos positivos => casi no emborrona. Sin el mapa (slot 1 = blanco) cae al
    // umbral del uniforme y se comporta como el FXAA puro (tier Media solo-FXAA).
    if (FxaaFlags.x > 0.5) {
        edgeThreshold = texture(EdgeMapSampler, texCoord).a;
    }
    float blendStrength = DepthEdgeKernel.x;
    int maxIterations = max(1, int(DepthEdgeKernel.y + 0.5));
    float texelScale = DepthEdgeKernel.z;
    float noiseControl = DepthEdgeKernel.w;

    // ------------------------------------------------------------------
    // (a) Referencia de luma POR CANAL DOMINANTE (mejora de HQAA).
    // ------------------------------------------------------------------
    float maxChannel = max(original.r, max(original.g, original.b));
    vec3 ref = (original.g == maxChannel) ? vec3(0.0, 1.0, 0.0)
             : (original.r == maxChannel) ? vec3(1.0, 0.0, 0.0)
             : vec3(0.0, 0.0, 1.0);
    float lumaM = dot(original, ref);

    // Vecinos cardinales.
    vec2 lengthSign = rcp;
    float lumaS = dot(texture(ColorSampler, texCoord + vec2(0.0, lengthSign.y)).rgb, ref);
    float lumaE = dot(texture(ColorSampler, texCoord + vec2(lengthSign.x, 0.0)).rgb, ref);
    float lumaN = dot(texture(ColorSampler, texCoord - vec2(0.0, lengthSign.y)).rgb, ref);
    float lumaW = dot(texture(ColorSampler, texCoord - vec2(lengthSign.x, 0.0)).rgb, ref);
    vec4 crossDelta = abs(lumaM - vec4(lumaS, lumaE, lumaN, lumaW));
    vec2 weightsHV = vec2(crossDelta.x + crossDelta.z, crossDelta.y + crossDelta.w);

    // Vecinos diagonales.
    const float HALF_ROOT2 = 0.70710678;
    vec2 diagStep = lengthSign * HALF_ROOT2;
    float lumaNW = dot(texture(ColorSampler, texCoord - diagStep).rgb, ref);
    float lumaSE = dot(texture(ColorSampler, texCoord + diagStep).rgb, ref);
    float lumaNE = dot(texture(ColorSampler, texCoord + vec2(diagStep.x, -diagStep.y)).rgb, ref);
    float lumaSW = dot(texture(ColorSampler, texCoord + vec2(-diagStep.x, diagStep.y)).rgb, ref);
    vec4 diagDelta = abs(lumaM - vec4(lumaNW, lumaSE, lumaNE, lumaSW));
    vec2 weightsDI = vec2(diagDelta.w + diagDelta.z, diagDelta.x + diagDelta.y);

    // Orientacion del span: H/V contra diagonal. `xor` del original (HLSL) == "difieren".
    bool diagSpan = max(weightsDI.x, weightsDI.y) * float(weightsDI.x != weightsDI.y)
            > max(weightsHV.x, weightsHV.y);
    bool inverseDiag = diagSpan && (weightsDI.y > weightsDI.x);
    bool horzSpan = weightsHV.x > weightsHV.y;

    // Early exit: sin contraste suficiente, copia.
    float range = max(max(max(crossDelta.x, crossDelta.y), max(crossDelta.z, crossDelta.w)),
                      max(max(diagDelta.x, diagDelta.y), max(diagDelta.z, diagDelta.w)));
    if (range < edgeThreshold) {
        fragColor = vec4(original, 1.0);
        return;
    }

    // ------------------------------------------------------------------
    // Extremos del span segun la orientacion (equivalente a HQAAMovc).
    // ------------------------------------------------------------------
    float lumaNPx = lumaN;
    float lumaNPy = lumaS;
    if (!horzSpan) {
        lumaNPx = lumaW;
        lumaNPy = lumaE;
    }
    if (diagSpan) {
        lumaNPx = lumaNW;
        lumaNPy = lumaSE;
    }
    if (diagSpan && inverseDiag) {
        lumaNPx = lumaSW;
        lumaNPy = lumaNE;
    }

    float gradientN = abs(lumaNPx - lumaM);
    float gradientP = abs(lumaNPy - lumaM);
    float lumaNN = lumaNPx + lumaM;
    if (gradientN >= gradientP && !diagSpan) {
        lengthSign = -lengthSign;
    }
    if (diagSpan && inverseDiag) {
        lengthSign.y = -lengthSign.y;
    }
    if (gradientP > gradientN) {
        lumaNN = lumaNPy + lumaM;
    }
    float gradientScaled = max(gradientN, gradientP) * 0.25;
    bool lumaMLTZero = (0.5 * -lumaNN + lumaM) < 0.0;

    // Paso de busqueda segun orientacion + punto de arranque.
    vec2 posB = texCoord;
    vec2 offNP = vec2(0.0, rcp.y * texelScale);
    if (horzSpan) {
        offNP = vec2(rcp.x * texelScale, 0.0);
    }
    if (diagSpan) {
        offNP = vec2(rcp.x * texelScale, rcp.y * texelScale);
    }
    if (diagSpan && inverseDiag) {
        offNP.y = -offNP.y;
    }
    // HQAAMovc con bool2 es POR COMPONENTE: x mueve si NO es horizontal (o diagonal),
    // y mueve si ES horizontal (o diagonal).
    if (!horzSpan || diagSpan) {
        posB.x += lengthSign.x * 0.333333;
    }
    if (horzSpan || diagSpan) {
        posB.y += lengthSign.y * 0.333333;
    }

    vec2 posN = posB - offNP;
    vec2 posP = posB + offNP;
    float lumaEndN = dot(texture(ColorSampler, posN).rgb, ref);
    float lumaEndP = dot(texture(ColorSampler, posP).rgb, ref);

    lumaNN *= 0.5;
    lumaEndN -= lumaNN;
    lumaEndP -= lumaNN;

    bool doneN = abs(lumaEndN) >= gradientScaled;
    bool doneP = abs(lumaEndP) >= gradientScaled;

    for (int i = 0; i < 32; i++) {
        if (i >= maxIterations || (doneN && doneP)) {
            break;
        }
        if (!doneN) {
            posN -= offNP;
            lumaEndN = dot(texture(ColorSampler, posN).rgb, ref) - lumaNN;
            doneN = abs(lumaEndN) >= gradientScaled;
        }
        if (!doneP) {
            posP += offNP;
            lumaEndP = dot(texture(ColorSampler, posP).rgb, ref) - lumaNN;
            doneP = abs(lumaEndP) >= gradientScaled;
        }
    }

    // Distancias al centro segun orientacion (la diagonal mide longitud real).
    vec2 dstNP = vec2(texCoord.y - posN.y, posP.y - texCoord.y);
    if (horzSpan) {
        dstNP = vec2(texCoord.x - posN.x, posP.x - texCoord.x);
    }
    if (diagSpan) {
        dstNP = vec2(length(texCoord - posN), length(posP - texCoord));
    }

    float endLuma = (dstNP.x < dstNP.y) ? lumaEndN : lumaEndP;
    bool goodSpan = (endLuma < 0.0) != lumaMLTZero;
    float blendClamp = goodSpan
            ? 1.0
            : (1.0 - abs(endLuma - lumaM) * noiseControl);
    float pixelOffset = abs(-(min(dstNP.x, dstNP.y) / (dstNP.y + dstNP.x)) + 0.5)
            * clamp(blendStrength, 0.0, blendClamp);

    float subpixOut = 1.0;
    if (!goodSpan) {
        // ABC + DEFGH del FXAA 3.11 stock (subpixel aliasing removal).
        subpixOut = ((2.0 * (lumaS + lumaE + lumaN + lumaW) + (lumaNW + lumaSE + lumaNE + lumaSW))
                * 0.083333 - lumaM) / range;
        float t = clamp(-2.0 * subpixOut + 3.0, 0.0, 1.0) * (subpixOut * subpixOut);
        subpixOut = t * t;
    }
    subpixOut *= pixelOffset;

    // Desplazamiento final del muestreo (mismo reparto por componente que posB).
    vec2 posM = texCoord;
    if (!horzSpan || diagSpan) {
        posM.x += lengthSign.x * subpixOut;
    }
    if (horzSpan || diagSpan) {
        posM.y += lengthSign.y * subpixOut;
    }

    fragColor = vec4(texture(ColorSampler, posM).rgb, 1.0);
}
