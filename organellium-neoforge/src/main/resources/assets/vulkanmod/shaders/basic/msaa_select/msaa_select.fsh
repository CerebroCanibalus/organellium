#version 450

// [DELTA v17] Resolve AA por MSAA + GAA con GATE de profundidad (ON por defecto).
//
// PRODUCTO (escalera del menu, AaOptions): Off = sin AA | Bajo = MSAA 2x | Alto = MSAA 4x.
// El resolve corre en el limite de la GUI (post-mano) => mundo + mano con AA, GUI nitida.
//
// COMO FUNCIONA (diseno final 2026-10-14, tras las 3 mediciones del General):
//  1) El CLASIFICADOR (binding 3, depth resuelta 1x) decide POR PIXEL si hay borde real:
//     silueta (terreno con vecino cielo) o escalon >= edgeBlocksLow bloques (2da
//     diferencia de 1/dist escalada por z^2 => paso en bloques; el ruido de cuantizacion
//     del D24 tambien escala con z^2 y lo cubre el piso CURV_NOISE = DepthEdgeParams.w).
//  2) Borde real => PROMEDIO de las N muestras (DepthEdgeParams.x = 1): el AA clasico,
//     suave; en los bordes alpha de las hojas (cutout) entrega el blend correcto.
//  3) Sin borde (costura coplanar, escalon de 1 bloque, terreno liso) => el pixel queda
//     INTACTO (sample 0): ni mezcla ni dither => los bloques se quedan NITIDOS
//     (regla de oro: NO se aliasean bloques individuales).
//
// POR QUE NO "SELECCION GAA" SIN GATE (medido, no teorico): sin un downsample que la
// promedie, la seleccion deja un dither a escala de PIXEL ENTERO (en SSAA lo promedia el
// present; en MSAA no hay) => rejilla sobre los bloques y dientes de sierra dentro de las
// hojas. Y el promedio SIN gate deja banda de medio valor en CADA escalon de 1 bloque.
// Por eso el gate es el mecanismo que cumple a la vez "sin rejilla" + "hojas/cumulos
// suaves".
//
// Overrides: -Dorganellium.render.depthEdgeAA=false (opt-out => promedia en TODO),
//   -Dorganellium.render.depthEdgeAA.response=select (respuesta GAA pura, A/B).
// Debug (-Dorganellium.render.depthEdgeAA.debug=...): 1 mask | 2 delta | 3 blur (escala
//   de color calibrada: magenta=silueta; azul .125 cian .25 verde .5 amarillo 1 naranja 2
//   rojo >=4 bloques) | 4 depth | 5 spread.

layout(binding = 0) uniform UBO {
    // x = enable (0 off, 1 PROMEDIO, 2 SELECCION), y = edgeBlocksLow, z = edgeBlocksHigh,
    // w = CURV_NOISE (piso de cuantizacion D24 del clasificador)
    vec4 DepthEdgeParams;
    // x = A, y = B (dist_bloques = B/(d-A)), z = debug, w = SKY DEPTH (umbral de cielo)
    vec4 DepthEdgeProj;
    // x = nSamples, y = dither (0 ruido blanco / 1 IGN), z = phase, w = GATE (0 off / 1 on)
    vec4 DepthEdgeKernel;
    // [DELTA PlaneEdgeAA 2026-10-14] x = enable (1 => clasifica por IDENTIDAD DE PLANO),
    // y = umbral de escalon en bloques, z = perpendiculares reciben AA (0/1), w = debug
    // propio (0 off, 1 mask, 7 axis, 8 plane, 9 info).
    vec4 PlaneEdgeParams;
    mat4 FogInvMVPMat;
    mat4 FogPrevMVP;
    vec3 FogCameraPos;
    vec3 FogPrevCameraPos;
};

layout(binding = 1) uniform sampler2DMS MsaaColor;    // muestras de color
layout(binding = 2) uniform sampler2DMS MsaaDepth;    // muestras de PROFUNDIDAD (debug 5)
layout(binding = 3) uniform sampler2D ResolvedDepth;  // depth resuelta 1x (clasificador)
// [DELTA PlaneEdgeAA] muestras de la IDENTIDAD DE PLANO (2o attachment, RGBA16F):
// xyz = normal geometrica plana de la cara, w = constante de plano exacta.
layout(binding = 4) uniform sampler2DMS MsaaNormal;

layout(location = 0) in vec2 texCoord;
layout(location = 0) out vec4 fragColor;

float rand3dTo1d(vec3 value, vec3 dotDir) {
    vec3 smallValue = sin(value);
    float random = dot(smallValue, dotDir);
    return fract(sin(random) * 143758.5453);
}

float ign(vec2 px) {
    return fract(52.9829189 * fract(dot(px, vec2(0.06711056, 0.00583715))));
}

// [FIX #A v2 2026-10-14] Altura EXACTA de la superficie golpeada por el rayo de un pixel:
// reconstruccion del mundo desde su DEPTH: P = inv(proj*view) * (ndc.xy, d, 1) => h = P.y.
// FogInvMVPMat tiene zZeroToOne (igual que el buffer, [0,1]) y FogCameraPos es la camara
// del frame (capturados cada frame por VRenderSystem.captureWorldViewMatrix).
float worldY(vec2 uv, float depth) {
    vec4 p = FogInvMVPMat * vec4(2.0 * uv - 1.0, depth, 1.0);
    return p.y / max(abs(p.w), 1.0e-9);
}

// Escala de color de calibracion (log2): azul 0.125 | cian 0.25 | verde 0.5 |
// amarillo 1 | naranja 2 | rojo >= 4 (unidades de bloque).
vec3 colorScale(float v) {
    float lv = clamp((log2(max(v, 1.0e-3)) + 3.0) / 6.0, 0.0, 1.0);
    if (lv < 0.3333) {
        return mix(vec3(0.0, 0.0, 1.0), vec3(0.0, 1.0, 1.0), lv * 3.0);
    } else if (lv < 0.6666) {
        return mix(vec3(0.0, 1.0, 1.0), vec3(1.0, 1.0, 0.0), (lv - 0.3333) * 3.0);
    }
    return mix(vec3(1.0, 1.0, 0.0), vec3(1.0, 0.0, 0.0), (lv - 0.6666) * 3.0);
}

// ---------------------------------------------------------------------------
// [DELTA PlaneEdgeAA 2026-10-14] Mascara por IDENTIDAD DE PLANO
// (docs/architecture/aa-plane-edge.md). Espejo exacto de la politica de Cytoplasm
// (team.visceral.cytoplasm.voxel.PlaneId / PlaneEdgePolicy): los tests JUnit de alla
// verifican esta misma tabla OFFLINE, sin lanzar el cliente.
// ---------------------------------------------------------------------------

// [DELTA PlaneEdgeAA] Cap de DISTANCIA (en bloques) SOLO para el veredicto STEP.
// A partir de aca un pixel abarca varios bloques de la escalera voxel: el escalonado de
// 1-2 bloques entra por encima del umbral y el STEP dispararia sobre terreno lejano
// (medido en cliente: "aumenta con la distancia"). Los otros veredictos NO se limitan:
// coplanar es exacto a cualquier distancia (el plano no se cuantiza), el follaje tambien
// y la silueta la decide el centinela. Debe coincidir con PlaneEdgeAA.STEP_MAX_DISTANCE
// (no hay canal para compartirla entre Java y GLSL).
const float PLANE_STEP_MAX_DISTANCE = 160.0;

// Eje dominante de la normal plana (espejo de PlaneId.axisOf: umbral AXIS_DOMINANCE=0.9
// y desempate X > Y > Z solo cuando ya hay un eje dominante).
// Las caras NO axis-aligned (hojas/cross-quads a 45 grados) devuelven 3 = DIAGONAL: es una
// clase ESTABLE. Sin ella el desempate oscila entre X y Z con el ruido de las derivadas
// (medido en cliente: "el pasto a veces azul, a veces rojo") y genera bordes falsos dentro
// de la MISMA hoja.
int planeAxis(vec3 n) {
    vec3 a = abs(n);
    if (a.x >= a.y && a.x >= a.z) return a.x >= 0.9 ? 0 : 3;
    if (a.y >= a.z) return a.y >= 0.9 ? 1 : 3;
    return a.z >= 0.9 ? 2 : 3;
}

// Hay cara en el fragmento? El centinela es el clear del 2o attachment (0,0,0,0)
// => cielo, entidades, agua y GUI no tienen identidad de plano.
bool planeHasInfo(vec3 n) {
    return dot(n, n) > 0.5;
}

// Constante de plano cuantizada a 1/16 de bloque (misma unidad que PlaneId.planeKey):
// absorbe el ruido de las derivadas y hace que "mismo plano" sea comparar ENTEROS.
int planeKey(float c) {
    return int(round(c * 16.0));
}

// VEREDICTO del borde entre el plano del centro y el del vecino en q (espejo de
// PlaneEdgePolicy.Verdict). Codigos:
//   0 UNKNOWN        ninguno tiene plano (cielo contra cielo)
//   1 COPLANAR       mismo plano exacto: costura coplanar, NO es borde
//   2 STEP_MENOR     mismo eje, delta < umbral
//   3 STEP_AA        mismo eje, delta >= umbral (cumulo) => AA
//   4 PERPENDICULAR  ejes distintos, AMBOS axis-aligned (tapa/lateral de un escalon)
//   5 FOLIAGE        ejes distintos con una cara DIAGONAL (hojas) => AA siempre
//   6 SILHOUETTE     uno con plano y el otro no (cielo/entidad) => AA
int planeNeighborVerdict(ivec2 q, bool info0, int ax0, int k0, float tBlocks) {
    vec4 nN = texelFetch(MsaaNormal, q, 0);
    bool infoN = planeHasInfo(nN.xyz);
    if (!info0 && !infoN) {
        return 0;
    }
    if (info0 != infoN) {
        return 6;
    }
    int axN = planeAxis(nN.xyz);
    if (axN != ax0) {
        return (ax0 == 3 || axN == 3) ? 5 : 4;
    }
    float stepBlocks = abs(float(planeKey(nN.w) - k0)) / 16.0;
    if (stepBlocks <= 0.0) {
        // [DELTA PlaneEdgeAA 2026-10-14] Con umbral <= 0 la COSTURA COPLANAR tambien entra
        // al AA. Es el A/B de la regla de oro: dos bloques coplanares son casi identicos
        // (promediar es inofensivo) y en las fronteras entre bloques DISTINTOS da la
        // transicion correcta. La regla de oro original salio de mediciones contaminadas
        // por el bug de la muestra 0 (ver seccion 13 del doc).
        return PlaneEdgeParams.y <= 0.0 ? 3 : 1;
    }
    if (tBlocks > PLANE_STEP_MAX_DISTANCE) {
        return 2;                                   // lejos: la escalera voxel se aliasa
    }
    return stepBlocks >= PlaneEdgeParams.y ? 3 : 2;
}

// Recibe AA ese veredicto? (espejo de PlaneEdgePolicy.appliesAA: perpendicular solo si el
// flag esta ON -- default OFF, porque el borde superior de CADA escalon de 1 bloque es
// perpendicular y activarlo dibuja las lineas de nivel de la escalera; el follaje y la
// silueta SIEMPRE; el escalon segun el umbral).
bool verdictAppliesAA(int v) {
    if (v == 3 || v == 5 || v == 6) {
        return true;
    }
    if (v == 4) {
        return PlaneEdgeParams.z > 0.5;
    }
    return false;
}

// Respuesta en un borde APROBADO: PROMEDIO (default) o SELECCION (override de A/B).
// [DELTA PlaneEdgeAA 2026-10-14] PROMEDIO CONSCIENTE DEL CIELO: las muestras cuyo depth
// es cielo NO entran en el promedio. Sin esto, en una silueta el promedio mezcla el bloque
// con el cielo (que es CLARO) => una linea BLANCA sobre cada borde (medido en cliente,
// empeora con la distancia: hay mas pixeles sub-pixel bloque/cielo). Es el mismo criterio
// que ya usaba el shader de depth ("los taps en sky reemplazan su color por el de center").
vec3 resolvePixel(ivec2 px, int n) {
    if (DepthEdgeParams.x > 1.5) {
        // SELECCION: dither del autor con la fase TEMPORAL del frame en el hash.
        float phase = DepthEdgeKernel.z;
        int dither = int(DepthEdgeKernel.y + 0.5);
        vec3 screenCoords = vec3(floor(gl_FragCoord.x) + 0.5, phase, floor(gl_FragCoord.y) + 0.5);
        float d = (dither == 1)
                ? ign(gl_FragCoord.xy + phase * 5.0)
                : rand3dTo1d(screenCoords, vec3(12.9898, 78.233, 37.719));
        int s = int(d * float(n)) % n;
        return texelFetch(MsaaColor, px, s).rgb;
    }

    // PROMEDIO (default): el AA clasico sobre las N muestras.
    // [DELTA 2026-10-14] El SKIP de cielo esta DESACTIVADO por defecto (DepthEdgeProj.w < 0
    // = "sin skip"). MEDIDO EN CLIENTE (debug=change): con el skip activo el resolve
    // salteaba TODAS las muestras (el terreno se leia como cielo) => counted == 0 =>
    // devolvia la muestra 0 => CERO AA en toda la pantalla (R=0 G=0 B>0 = pantalla azul),
    // aunque la mascara encienda y el MSAA produzca muestras distintas.
    // Opt-in: -Dorganellium.render.depthEdgeAA.skySkip=true.
    float sky = DepthEdgeProj.w;
    bool skySkip = sky > 0.0;
    vec3 acc = vec3(0.0);
    int counted = 0;
    for (int i = 0; i < 4; i++) {
        if (i >= n) {
            break;
        }
        if (skySkip && texelFetch(MsaaDepth, px, i).r >= sky) {
            continue;                       // muestra de cielo: no se mezcla HACIA el fondo
        }
        acc += texelFetch(MsaaColor, px, i).rgb;
        counted++;
    }
    if (counted == 0) {
        return texelFetch(MsaaColor, px, 0).rgb;   // todo cielo: nada que promediar
    }
    return acc / float(counted);
}

void main() {
    ivec2 px = ivec2(gl_FragCoord.xy);
    int n = max(1, int(DepthEdgeKernel.x + 0.5));
    int dbg = int(DepthEdgeProj.z + 0.5);
    // [DELTA PlaneEdgeAA] debug propio (1 = mask compartido, 7 = axis, 8 = plane, 9 = info).
    int pdbg = int(PlaneEdgeParams.w + 0.5);

    vec3 color0 = texelFetch(MsaaColor, px, 0).rgb;

    // Kill-switch: sin AA (Off del menu / taaActive apagado).
    if (DepthEdgeParams.x < 0.5) {
        fragColor = vec4(color0, 1.0);
        return;
    }

    bool gate = DepthEdgeKernel.w > 0.5;

    // Opt-out del gate: respuesta en TODO el cuadro (el PROMEDIO ahi es el resolve MSAA
    // clasico: suave pero con banda de medio valor en cada escalon de 1 bloque).
    if (!gate && dbg == 0) {
        fragColor = vec4(resolvePixel(px, n), 1.0);
        return;
    }

    // ---------------- clasificador sobre la depth resuelta 1x ----------------
    float A = DepthEdgeProj.x;
    float B = DepthEdgeProj.y;

    ivec2 size = textureSize(ResolvedDepth, 0);
    ivec2 maxP = size - ivec2(1);
    ivec2 p = clamp(px, ivec2(0), maxP);
    // [DELTA 2026-10-14] sky < 0 => skip de cielo DESACTIVADO (ver resolvePixel). Guarda
    // isSky/skyN/stepH: con sky negativo las comparaciones d>=sky darian "todo cielo" y
    // "toda silueta" => hay que gatearlas para no romper el clasificador dormido.
    float sky = DepthEdgeProj.w;
    bool skySkip = sky > 0.0;

    float d0 = texelFetch(ResolvedDepth, p, 0).r;
    float dL = texelFetch(ResolvedDepth, clamp(p + ivec2(-1, 0), ivec2(0), maxP), 0).r;
    float dR = texelFetch(ResolvedDepth, clamp(p + ivec2(1, 0), ivec2(0), maxP), 0).r;
    float dU = texelFetch(ResolvedDepth, clamp(p + ivec2(0, -1), ivec2(0), maxP), 0).r;
    float dD = texelFetch(ResolvedDepth, clamp(p + ivec2(0, 1), ivec2(0), maxP), 0).r;

    // Debug 4: depth cruda como rampa de distancia (prueba de vida del camino de depth).
    if (dbg == 4) {
        float v = clamp((1.0 / max((d0 - A) / B, 1.0e-9)) / 256.0, 0.0, 1.0);
        fragColor = vec4(vec3(1.0 - v), 1.0);
        return;
    }

    // Debug 6: INTEGRIDAD del snapshot - |z_vivo(sample 0 del MISMO frame) - z_snapshot|
    // en bloques. Si el snapshot NO corresponde a lo que se dibuja (stale/desfasado),
    // las costuras del terreno salen amarillo/rojo; si los datos estan bien, azul/cian
    // (< 0.5) en TODO el cuadro y el problema del clasificador seria la matematica.
    // (El sample 0 esta ~0.25px desplazado del centro => en pendientes rasantes cian.)
    if (dbg == 6) {
        float dLive = texelFetch(MsaaDepth, px, 0).r;
        float zLive = 1.0 / max((dLive - A) / B, 1.0e-9);
        float zSnap = 1.0 / max((d0 - A) / B, 1.0e-9);
        fragColor = vec4(colorScale(abs(zLive - zSnap)), 1.0);
        return;
    }

    // [DELTA 2026-10-14] gateadas por skySkip: con sky negativo (skip off) d>=sky daria
    // "todo cielo"/"toda silueta" y romperia el clasificador dormido.
    bool isSky = skySkip && d0 >= sky;
    bool skyN = skySkip && ((dL >= sky) || (dR >= sky) || (dU >= sky) || (dD >= sky));
    bool silhouette = !isSky && skyN;

    // Clasificador: 2da diferencia de 1/dist escalada por el producto de distancias =>
    // paso en BLOQUES (1/dist es afine en screen space para cualquier plano => en superficies
    // lisas ~0). El piso DepthEdgeParams.w cubre el ruido del D24 (tambien ~z^2).
    // [DELTA PlaneEdgeAA] Con la mascara por PLANO encendida este camino queda DORMIDO
    // (kill-switch: PlaneEdgeParams.x = 0 lo reactiva tal cual estaba).
    float delta = 0.0;
    if (PlaneEdgeParams.x < 0.5 && !isSky) {
        float id0 = (d0 - A) / B;
        float idL = (dL - A) / B;
        float idR = (dR - A) / B;
        float idU = (dU - A) / B;
        float idD = (dD - A) / B;

    // [FIX #A v2 2026-10-14] Clasificador sobre la ALTURA EXACTA h (worldY) de cada pixel.
    // La v1 (primera diferencia de |dt|*sin) fallaba en vista rasante: ahi el DEPTH cambia
    // muchisimo por pixel (50+ bloques cerca del horizonte) aunque la superficie sea
    // HORIZONTAL => falso rojo en el medio de pantalla. Con la 2da DIFERENCIA de h:
    //  - plano horizontal: h = constante => 0 EXACTO (sin importar la distancia/angulo);
    //  - pendiente suave: h lineal en pantalla => 2da diferencia ~solo curvatura proyectiva;
    //  - ESCALON real: h salta => 2da diferencia ~= dh => invariante a la distancia
    //    (1 bloque ~1 => nitido; cumulo de 3 ~3 => AA).
    // El ruido D24 en h es ~0.0015 a t=400 => el piso constante (DepthEdgeParams.w) basta.
    // SOLO con los 4 vecinos terreno: en la frontera terreno/cielo manda la SILUETA.
    vec2 texelUV = 1.0 / vec2(size);
    float h0 = worldY(texCoord, d0);
    float stepH = 0.0;
    if (skySkip && dL < sky && dR < sky) {
        float hL = worldY(texCoord - vec2(texelUV.x, 0.0), dL);
        float hR = worldY(texCoord + vec2(texelUV.x, 0.0), dR);
        stepH = max(stepH, abs(hL + hR - 2.0 * h0));
    }
    if (skySkip && dU < sky && dD < sky) {
        float hU = worldY(texCoord - vec2(0.0, texelUV.y), dU);
        float hD = worldY(texCoord + vec2(0.0, texelUV.y), dD);
        stepH = max(stepH, abs(hU + hD - 2.0 * h0));
    }

    delta = max(0.0, stepH - DepthEdgeParams.w);

    // [FIX #A v3] CAP DE DISTANCIA (va DESPUES de calcular delta; si no lo pisa):
    // a partir de ~200 bloques un pixel abarca varios bloques de la escalera voxel y sus
    // escalones de 1 bloque se ALIASAN en saltos de 4+ bloques/pixele => indistinguibles
    // de un cumulo real (limite de informacion, no de formula; medido por el General:
    // el rojo siguiendo las colinas lejanas). El gate interior solo es confiable donde
    // los dientes estan resueltos (campo cercano). La SILUETA (horizonte) NO depende de
    // esto: sigue a cualquier distancia.
    float t0blocks = DepthEdgeProj.y / min(d0 - DepthEdgeProj.x, -1.0e-9);
    if (t0blocks > 200.0) {
        delta = 0.0;
    }
    }

    // ---------------- [DELTA PlaneEdgeAA] clasificador por IDENTIDAD DE PLANO ----------------
    // Reemplaza la FUENTE de la mascara: en vez de INFERIR la geometria reconstruyendo el
    // depth (con su techo de informacion), compara el PLANO que escribio el rasterizador
    // (docs/architecture/aa-plane-edge.md). No usa la profundidad en ningun punto.
    bool planeEdge = false;
    int planeVerdict = 0;
    if (PlaneEdgeParams.x > 0.5) {
        vec4 n0 = texelFetch(MsaaNormal, px, 0);
        bool info0 = planeHasInfo(n0.xyz);
        int ax0 = planeAxis(n0.xyz);
        int k0 = planeKey(n0.w);
        // Distancia del pixel en BLOQUES: el UNICO termino del clasificador que depende de
        // la distancia (y solo para el cap del STEP). d0 ya esta leido arriba.
        float tBlocks = B / min(d0 - A, -1.0e-9);
        int vL = planeNeighborVerdict(clamp(p + ivec2(-1, 0), ivec2(0), maxP), info0, ax0, k0, tBlocks);
        int vR = planeNeighborVerdict(clamp(p + ivec2( 1, 0), ivec2(0), maxP), info0, ax0, k0, tBlocks);
        int vU = planeNeighborVerdict(clamp(p + ivec2( 0,-1), ivec2(0), maxP), info0, ax0, k0, tBlocks);
        int vD = planeNeighborVerdict(clamp(p + ivec2( 0, 1), ivec2(0), maxP), info0, ax0, k0, tBlocks);
        planeVerdict = max(max(vL, vR), max(vU, vD));
        planeEdge = verdictAppliesAA(vL) || verdictAppliesAA(vR)
                 || verdictAppliesAA(vU) || verdictAppliesAA(vD);
    }

    bool realEdge = (PlaneEdgeParams.x > 0.5)
            ? planeEdge
            : (silhouette || (delta >= DepthEdgeParams.y));

    // Debug 5: RANGO de las muestras MSAA (dMax-dMin) en bloques con zRef corregido.
    if (dbg == 5) {
        float dMin = 1.0;
        float dMax = 0.0;
        for (int i = 0; i < 4; i++) {
            if (i >= n) {
                break;
            }
            float di = texelFetch(MsaaDepth, px, i).r;
            dMin = min(dMin, di);
            dMax = max(dMax, di);
        }
        float zRef = 1.0 / max((d0 - A) / B, 1.0e-9);
        fragColor = vec4(colorScale((dMax - dMin) * zRef * zRef / abs(B)), 1.0);
        return;
    }
    // [DELTA PlaneEdgeAA] Debug 7 (axis): pinta el EJE del plano => 3 colores planos.
    // PRUEBA DE VIDA del colapso coplanar: el terreno debe verse en 3 colores PLANOS,
    // SIN patron por bloque. Si aparece un patron por bloque, el colapso no esta ocurriendo.
    if (pdbg == 7) {
        vec4 n0 = texelFetch(MsaaNormal, px, 0);
        vec3 c = vec3(0.08);
        if (planeHasInfo(n0.xyz)) {
            int ax = planeAxis(n0.xyz);
            // 3 = DIAGONAL (hojas/cross-quads) => amarillo, para poder VERLA.
            c = (ax == 0) ? vec3(1.0, 0.0, 0.0)
              : ((ax == 1) ? vec3(0.0, 1.0, 0.0)
              : ((ax == 2) ? vec3(0.0, 0.2, 1.0) : vec3(1.0, 1.0, 0.0)));
        }
        fragColor = vec4(c, 1.0);
        return;
    }
    // Debug 8 (plane): rampa por la CONSTANTE de plano cuantizada (1/16 de bloque):
    // verifica que es estable y entera (bandas planas por cara, sin ruido).
    if (pdbg == 8) {
        vec4 n0 = texelFetch(MsaaNormal, px, 0);
        float k = planeHasInfo(n0.xyz) ? float(planeKey(n0.w)) : 0.0;
        fragColor = vec4(vec3(fract(k / 64.0)), 1.0);
        return;
    }
    // Debug 9 (info): verde = hay identidad de plano (terreno), rojo = centinela
    // (cielo / entidad / agua / GUI).
    if (pdbg == 9) {
        vec4 n0 = texelFetch(MsaaNormal, px, 0);
        fragColor = vec4(planeHasInfo(n0.xyz) ? vec3(0.0, 1.0, 0.0) : vec3(1.0, 0.0, 0.0), 1.0);
        return;
    }
    // Debug 11 (spread de COLOR): |s_i - s_0| en grises (x4 para visibilidad). PRUEBA DE
    // VIDA DEL MSAA: si sale NEGRO en todo el cuadro, las muestras tienen el MISMO color =>
    // el promedio no tiene material que mezclar (promedio == sample 0) => "no se ve el AA"
    // aunque la mascara encienda. Si sale brillante en los bordes, el MSAA si produce
    // muestras distintas y el problema estaria en la respuesta.
    if (pdbg == 11) {
        vec3 s0 = texelFetch(MsaaColor, px, 0).rgb;
        vec3 spread = vec3(0.0);
        for (int i = 1; i < 4; i++) {
            if (i >= n) {
                break;
            }
            spread = max(spread, abs(texelFetch(MsaaColor, px, i).rgb - s0));
        }
        fragColor = vec4(spread * 4.0, 1.0);
        return;
    }
    // Debug 12 (SALUD DEL AA): las 3 senales de la cadena en un solo cuadro, para no
    // depender de varias corridas.
    //   R = CAMBIO que produce el resolve: |resolvePixel - muestra0| x4.
    //       NEGRO => el resolve devuelve la muestra 0 tal cual => el AA no cambia NADA.
    //   G = MUESTRAS contadas por el promedio / 4 (n=2 => 0.5 si cuenta las 2).
    //       NEGRO => el promedio saltea TODAS las muestras (las lee como cielo) => devuelve
    //       la muestra 0 => cero AA. Es el sospechoso principal.
    //   B = SPREAD de color entre muestras x4.
    //       NEGRO => las muestras son IDENTICAS => el MSAA no produce variedad => el AA no
    //       tiene material que mezclar (falla del MSAA, no de la mascara).
    if (pdbg == 12) {
        vec3 s0 = texelFetch(MsaaColor, px, 0).rgb;
        vec3 spread = vec3(0.0);
        int counted = 0;
        float sky = DepthEdgeProj.w;
        for (int i = 0; i < 4; i++) {
            if (i >= n) {
                break;
            }
            spread = max(spread, abs(texelFetch(MsaaColor, px, i).rgb - s0));
            if (texelFetch(MsaaDepth, px, i).r < sky) {
                counted++;
            }
        }
        vec3 aa = resolvePixel(px, n);
        float change = length(abs(aa - s0));
        fragColor = vec4(change * 4.0, float(counted) / 4.0,
                max(spread.r, max(spread.g, spread.b)) * 4.0, 1.0);
        return;
    }
    // Debug 1 (mask): rojo donde el gate PROMEDIA. El mundo va en ESCALA DE GRISES
    // atenuada (sin color propio) para que "costura del propio render" (gris) y "el gate
    // disparando" (rojo) NO se puedan confundir.
    if (dbg == 1 || pdbg == 1) {
        float g = dot(color0, vec3(0.299, 0.587, 0.114)) * 0.35;
        fragColor = vec4(mix(vec3(g), vec3(1.0, 0.0, 0.0), realEdge ? 1.0 : 0.0), 1.0);
        return;
    }
    // Debug 10 (verdict): POR QUE cada pixel es (o no es) borde. Diagnostico decisivo.
    //   negro sin info | azul coplanar | cian escalon menor | verde escalon con AA
    //   amarillo perpendicular (nitido por defecto) | magenta follaje (AA) | rojo silueta (AA)
    if (pdbg == 10) {
        vec3 c = (planeVerdict == 1) ? vec3(0.0, 0.0, 0.35)
               : (planeVerdict == 2) ? vec3(0.0, 0.7, 0.8)
               : (planeVerdict == 3) ? vec3(0.0, 1.0, 0.0)
               : (planeVerdict == 4) ? vec3(1.0, 1.0, 0.0)
               : (planeVerdict == 5) ? vec3(1.0, 0.0, 1.0)
               : (planeVerdict == 6) ? vec3(1.0, 0.0, 0.0)
               : vec3(0.0);
        fragColor = vec4(c, 1.0);
        return;
    }
    // Debug 2 (delta, grises) / 3 (blur, escala de color calibrada).
    if (dbg == 2) {
        fragColor = vec4(vec3(clamp(delta, 0.0, 1.0)), 1.0);
        return;
    }
    if (dbg == 3) {
        fragColor = vec4(silhouette ? vec3(1.0, 0.0, 1.0) : colorScale(delta), 1.0);
        return;
    }

    // Sin borde real => pixel INTACTO (costura coplanar, escalon de 1 bloque, terreno
    // liso): sample 0 tal cual. Es lo que evita la rejilla por bloque.
    if (!realEdge) {
        fragColor = vec4(color0, 1.0);
        return;
    }

    // Borde real (silueta / cumulo de 2+ bloques / borde alpha de hojas) => respuesta.
    fragColor = vec4(resolvePixel(px, n), 1.0);
}
