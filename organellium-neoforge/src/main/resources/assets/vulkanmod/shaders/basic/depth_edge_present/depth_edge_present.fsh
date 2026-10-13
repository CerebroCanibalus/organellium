#version 450

// [DELTA] DepthEdgeAA v5 (2026-10-12): present fullscreen guiado por profundidad,
// AA SELECTIVO (decision del General: suavizar bordes de GRUPOS de bloques, no
// costuras de 1 bloque - el MSAA mezcla en cada seam del mesher por-bloque y ese
// blend ES el artefacto). Muestrea el color del mundo (binding 1) y la DEPTH
// RESUELTA 1x (binding 2, D32_SFLOAT, ya transicionada a SHADER_READ_ONLY por
// DefaultMainPass) y aplica suavizado SOLO donde el paso de depth linealizado
// supera edgeBlocksLow: mascara smoothstep(low, high, deltaBloques) + blend A LO
// LARGO de la costura (tangente = perpendicular al gradiente de 1/dist, taps
// +/-1,2,3 px). Con enable=0 (flag OFF) el shader solo copia el color.
//
// Linealizacion (matriz real del mundo: near=0.05, far=chunks*64, Matrix4fM
// zZeroToOne + remapeo VRenderSystem => rango [0.5,1.0]):
//   dist_bloques(d) = B/(d - A)   con A ~= 1.00005, B ~= -0.025 (uniforms)
//
// Clasificador (delta en UNIDADES DE BLOQUE, inmune a vision rasante):
//   1/dist es afine en screen space para superficies planas a cualquier angulo
//   => su 2da diferencia ~0 en planos (sin AA sobre el suelo lejano) y
//   ~= paso/(z1*z2) en un seam; multiplicar por max(z0*zVecino) recupera el paso
//   en bloques. delta < edgeBlocksLow (1.5) => escalones de 1 bloque NITIDOS;
//   delta >= low => blend de grupo (rampa hasta high = 3.0).
// Cielo: el pixel CENTRO sky queda intacto (mask 0); un pixel de TERRENO con
// vecino sky (delta enorme) SI se mezcla = silueta suavizada contra el cielo, y
// los taps tangentes que caen en sky reemplazan su color por center (no se
// mezcla HACIA el fondo => sin halo).

layout(binding = 0) uniform UBO {
    // x = enable, y = edgeBlocksLow, z = edgeBlocksHigh, w = CURV_NOISE
    vec4 DepthEdgeParams;
    // x = A, y = B (dist = B/(d-A)), z = debug (0 off, 1 mask, 2 delta), w = dSky
    vec4 DepthEdgeProj;
    // x = radio (px), y = sigma, z = strength (0..1), w = reservado  [AA v6 guiado por depth]
    vec4 DepthEdgeKernel;
};

layout(binding = 1) uniform sampler2D ColorSampler;
layout(binding = 2) uniform sampler2D DepthSampler;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

// Umbral de cielo = depth del borde real del terreno (DepthEdgeProj.w); el domo
// de cielo vive a distancia finita y su depth cae por debajo de 1.0 (el viejo
// test >=0.9999999 lo clasificaba como terreno => banda naranja en el horizonte).
float skyDepth() {
    return DepthEdgeProj.w;
}

float depthAt(ivec2 p, ivec2 maxP) {
    return texelFetch(DepthSampler, clamp(p, ivec2(0), maxP), 0).r;
}

// Distancia en bloques desde una depth cruda (ambos terminos negativos => > 0;
// el cielo d=1.0 linealiza a exactamente far).
float distBlocks(float d) {
    return DepthEdgeProj.y / (d - DepthEdgeProj.x);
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
    int dbg = int(DepthEdgeProj.z + 0.5);

    // Cielo: nunca se toca (mask 0). La silueta se suaviza desde el lado terreno.
    if (d0 >= skyDepth()) {
        fragColor = dbg == 0 ? vec4(center, 1.0) : vec4(0.05, 0.12, 0.30, 1.0);
        return;
    }

    float z0 = distBlocks(d0);

    float dL = depthAt(p + ivec2(-1, 0), maxP);
    float dR = depthAt(p + ivec2(1, 0), maxP);
    float dU = depthAt(p + ivec2(0, -1), maxP);
    float dD = depthAt(p + ivec2(0, 1), maxP);

    // Clasificador: paso estimado en bloques via 2da diferencia de 1/dist
    // (= (d - A)/B, sin division extra) escalada por la distancia de los
    // extremos; el piso CURV_NOISE descarta el ruido de cuantizacion D32.
    float id0 = 1.0 / z0;
    float idL = (dL - DepthEdgeProj.x) / DepthEdgeProj.y;
    float idR = (dR - DepthEdgeProj.x) / DepthEdgeProj.y;
    float idU = (dU - DepthEdgeProj.x) / DepthEdgeProj.y;
    float idD = (dD - DepthEdgeProj.x) / DepthEdgeProj.y;

    float zL = distBlocks(dL);
    float zR = distBlocks(dR);
    float zU = distBlocks(dU);
    float zD = distBlocks(dD);

    float mx = max(z0 * zL, z0 * zR);
    float my = max(z0 * zU, z0 * zD);

    float stepX = abs(idL + idR - 2.0 * id0) * mx - DepthEdgeParams.w * mx;
    float stepY = abs(idU + idD - 2.0 * id0) * my - DepthEdgeParams.w * my;

    float delta = max(0.0, max(stepX, stepY));
    float mask = smoothstep(DepthEdgeParams.y, DepthEdgeParams.z, delta);

    // Modos debug (organellium.render.depthEdgeAA.debug): mask = mascara en rojo,
    // delta = paso en bloques en escala de grises (fondo visible atenuado; 1
    // bloque ~ 0.4, >=3.4 satura). El mundo se muestra atenuado para poder ubicarse.
    if (dbg == 1) {
        // [DELTA v7] Debug del DETECTOR: mundo a brillo REAL + rojo FUERTE donde el
        // clasificador marca. Antes el mundo se atenuaba a 0.25 y el rojo se escalaba
        // por mask => un escalon de 1 bloque (mask~0.5) daba un rojo tenue ilegible.
        // Objetivo: verificar que el detector DELINEA los bordes de bloque.
        float on = mask > 0.02 ? 0.85 : 0.0;
        fragColor = vec4(mix(center, vec3(1.0, 0.0, 0.0), on), 1.0);
        return;
    }
    if (dbg == 2) {
        float v = clamp(0.15 + delta * 0.25, 0.0, 1.0);
        fragColor = vec4(v, v, v, 1.0);
        return;
    }

    // [DELTA v7] debug=blur: fuerza el kernel en TODO el cuadro (mask = 0.7) para
    // verificar que el MECANISMO del blend funciona: si el cuadro entero se ve
    // borroso, el blend corre y el problema estaba en la direccion del kernel; si no
    // se ve borroso, el problema esta en el present/UBO, no en el detector.
    if (dbg == 3) {
        mask = 0.7;
    }

    // Sin borde detectado => pixel intacto (planos y zonas internas de cara).
    if (mask <= 0.0) {
        fragColor = vec4(center, 1.0);
        return;
    }

    // [DELTA v7 guiado por depth] El detector decide DONDE (mask); el kernel decide
    // CUANTO (radio/sigma del nivel Bajo/Medio/Alto). Kernel GAUSSIANO 2D (disco)
    // CENTRADO en el pixel: en un borde el disco abarca AMBOS lados del escalon => el
    // pixel de borde se mezcla con el otro lado => el diente de sierra se suaviza.
    // (v6 usaba un kernel 1D ALINEADO a la tangente: el color a lo largo de un borde
    // es ~constante => avg ~= center => mix = NO-OP. Por eso el detector marcaba
    // perfecto y NO se veia ningun cambio. El AA se ve si y solo si el kernel cruza
    // el borde, no si lo recorre.)
    float radius = max(DepthEdgeKernel.x, 0.5);
    float sigma = max(DepthEdgeKernel.y, 0.5);
    float strength = DepthEdgeKernel.z;
    float denom = 2.0 * sigma * sigma;
    float r2 = radius * radius;

    vec2 texel = 1.0 / vec2(size);
    int r = int(ceil(radius));
    float wSum = 0.0;
    vec3 acc = vec3(0.0);
    for (int dy = -r; dy <= r; ++dy) {
        for (int dx = -r; dx <= r; ++dx) {
            float dd = float(dx * dx + dy * dy);
            if (dd > r2) {
                continue;
            }
            float w = exp(-dd / denom);
            vec2 uv = clamp(texCoord + vec2(float(dx), float(dy)) * texel, vec2(0.0), vec2(1.0));
            acc += texture(ColorSampler, uv).rgb * w;
            wSum += w;
        }
    }
    vec3 avg = acc / max(wSum, 1.0e-5);

    fragColor = vec4(mix(center, avg, clamp(mask * strength, 0.0, 1.0)), 1.0);
}
