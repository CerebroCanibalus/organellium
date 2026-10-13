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
        fragColor = vec4(mix(center * 0.25, vec3(1.0, 0.0, 0.0), mask), 1.0);
        return;
    }
    if (dbg == 2) {
        float v = clamp(0.15 + delta * 0.25, 0.0, 1.0);
        fragColor = vec4(v, v, v, 1.0);
        return;
    }

    // Sin borde de grupo => pixel intacto (escalones de 1 bloque nitidos, planos).
    if (mask <= 0.0) {
        fragColor = vec4(center, 1.0);
        return;
    }

    // Tangente al borde: perpendicular al gradiente de 1/dist (afin en planos =>
    // direccion estable; en un seam cruza el borde). Los taps son simetricos
    // (+/-) => el signo/orientacion del gradiente no importa. En UV: el paso de
    // un pixel del COLOR (misma resolucion que la depth: ambas del target offscreen).
    vec2 grad = vec2(idR - idL, idD - idU);
    if (dot(grad, grad) < 1.0e-16) {
        fragColor = vec4(center, 1.0);
        return;
    }

    vec2 texel = 1.0 / vec2(size);
    vec2 stepUv = normalize(vec2(-grad.y, grad.x)) * texel;

    // [DELTA] AA v6 guiado por depth: kernel GAUSSIANO 1D a lo largo de la tangente
    // (perpendicular al gradiente de 1/dist). El detector decide DONDE (mask); el
    // kernel decide CUANTO (radio/sigma del nivel del menu Bajo/Medio/Alto). Un tap
    // que cae en CIELO reemplaza su color por center => se suaviza la silueta sin
    // mezclar HACIA el fondo (sin halo). Pesos w(i) = exp(-i^2 / 2sigma^2).
    float radius = max(DepthEdgeKernel.x, 0.5);
    float sigma = max(DepthEdgeKernel.y, 0.5);
    float strength = DepthEdgeKernel.z;
    float denom = 2.0 * sigma * sigma;

    int r = int(ceil(radius));
    float wSum = 0.0;
    vec3 acc = vec3(0.0);
    for (int i = -r; i <= r; ++i) {
        float fi = float(i);
        if (abs(fi) > radius) {
            continue;
        }
        float w = exp(-(fi * fi) / denom);

        vec2 uv = clamp(texCoord + fi * stepUv, vec2(0.0), vec2(1.0));
        // [DELTA v7] Se usa el color REAL del tap (incluido el CIELO). Antes los taps
        // que caian en cielo se reemplazaban por center "para no mezclar hacia el
        // fondo" => en una SILUETA (el caso que el detector marca con mask 1) TODOS los
        // taps terminaban siendo center => avg == center => mix == center => CERO
        // suavizado (por eso la silueta de la mano era lo unico con rojo y nada se
        // suavizaba). Mezclar con el fondo ES el antialiasing de la silueta.
        vec3 s = texture(ColorSampler, uv).rgb;

        acc += s * w;
        wSum += w;
    }
    vec3 avg = acc / max(wSum, 1.0e-5);

    fragColor = vec4(mix(center, avg, clamp(mask * strength, 0.0, 1.0)), 1.0);
}
