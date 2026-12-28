#version 460
#extension GL_ARB_gpu_shader_fp64 : enable
#extension GL_ARB_gpu_shader_int64 : enable

// [DELTA] TAMIZ T5-MESHER-GPU (2026-12-25): MESHER DE CUBOS EN COMPUTE (cubo -> 4 vertices de 16 B).
//
// POR QUE EXISTE: la geometria del terreno se construia en CPU (`BuildTask.compile`: modelos, AO,
// luz suave, UV, color, tinte). Este kernel hace ese trabajo en GPU sobre las secciones "solo
// cubos": 1 invocacion por bloque (4096 por seccion, 64 workgroups de 64). Lee la rejilla 18x18x18
// (estado 24 bits + sky<<24 | block<<28) y el catalogo de descriptores (`CatalogoCubos`, 64 uints
// por estado), decide cara visible, calcula luz/AO (port literal de `SmoothLightPipeline` +
// `AoFaceData` + `AoNeighborInfo` para cara alineada completa), UV, color y escribe los 4 vertices
// en el formato de 16 B de `Vertice16`. La emision de indices/indirectos ya la hace
// `terrain_mesh.csh` (T2-COMPUTE) leyendo la misma arena de vertices compartida. (o_-)
//
// CONTRATO DE BITS: identico a `Vertice16` y a `CatalogoCubos` (mismo orden de campos, misma
// cuantizacion). El orden de los quads dentro de la seccion NO es determinista (atomicAdd): el
// conjunto de quads si lo es; para opacos (z-buffer) el orden no se ve. (o_-)
//
// Gateado por `organellium.mesher.gpu` (default true; kill-switch false). (^o^)

layout (local_size_x = 64) in;

layout (std430, binding = 0) readonly buffer Desc { uint desc[]; };
layout (std430, binding = 1) readonly buffer Inp { uint inp[]; };
layout (std430, binding = 2) writeonly buffer OutV { uint outv[]; };
layout (std430, binding = 3) buffer Ctr { uint ctr[]; };

layout (push_constant) uniform P {
    uint gridBase;     // base en uints de la rejilla 18^3 en `inp`
    uint tintBase;     // base en uints del tinte 16^3 en `inp`
    uint salidaBase;   // base en uints de la salida del job en `outv`
    uint ctrBase;      // indice del contador del job en `ctr` (ctr[ctrBase]=quads, +1=overflow)
    uint maxQuads;     // capacidad del job en quads
    uint flags;        // bit0 = hay tinte, bit1 = dobleCapa, bit2 = culling de hojas
    uint varianteBase; // base en uints de la variante 16^3 en `inp`
    uint descBase;     // uint donde empiezan los descriptores (0..nEstados-1 = mapa)
    int worldX;        // [DELTA] TAMIZ T5 OFFSET: origen de la seccion en bloques
    int worldZ;
    uint senoBase;     // [DELTA] TAMIZ T6 FLUIDOS: base de la tabla SIN de Mth.sin/cos
    uint maskBase;     // [DELTA] TAMIZ T7 FORMAS: base de la mascara de caras visibles
    uint maskFluidoBase; // [DELTA] TAMIZ T7 FORMAS: base de la mascara de caras del liquido
    // [DELTA] TAMIZ GPU-100 (2026-12-28): rango [bInicio, bFin) de bloques que emite esta parte;
    // una seccion que supera maxQuads se parte en varios jobs con rangos contiguos. (^o^)
    uint bInicio;
    uint bFin;
} push;

const int U_EST = 88;
const int CARA_BASE = 4;
const int CARA_UNTS = 10;

// Direcciones en orden de `Direction`: DOWN, UP, NORTH, SOUTH, WEST, EAST. (o_-)
const ivec3 DIR[6] = ivec3[6](
    ivec3(0, -1, 0), ivec3(0, 1, 0), ivec3(0, 0, -1),
    ivec3(0, 0, 1), ivec3(-1, 0, 0), ivec3(1, 0, 0));

// Laterales de cada cara en el orden de `AoNeighborInfo.faces`. (o_-)
const int LAT[6][4] = int[6][4](
    int[4](3, 4, 2, 5),   // DOWN  S,W,N,E
    int[4](2, 4, 3, 5),   // UP    N,W,S,E
    int[4](1, 5, 0, 4),   // NORTH U,E,D,W
    int[4](1, 4, 0, 5),   // SOUTH U,W,D,E
    int[4](1, 2, 0, 3),   // WEST  U,N,D,S
    int[4](1, 3, 0, 2));  // EAST  U,S,D,N

// Esquina geometrica (x | y<<1 | z<<2) de cada corner i de AoFaceData por cara. (o_-)
const int ESQ[6][4] = int[6][4](
    int[4](4, 0, 1, 5), int[4](2, 6, 7, 3), int[4](3, 1, 0, 2),
    int[4](6, 4, 5, 7), int[4](2, 0, 4, 6), int[4](7, 5, 1, 3));

// `getShade(dir, true)` de vanilla. (o_-)
const float SHADE[6] = float[6](0.5, 1.0, 0.8, 0.8, 0.6, 0.6);

const int FULL_BRIGHT = 0xF000F0;

struct CW {
    int lm;   // LightTexture.pack(block, sky) = block<<4 | sky<<20
    float ao; // unpackAO = aoi / 2048
    int op;
    int em;
    int fo;
};

int celda(int gx, int gy, int gz) {
    return int(push.gridBase) + gx + 18 * (gy + 18 * gz);
}

// Base del descriptor (variante 0) de un estado: las banderas de luz/oclusion no cambian por
// variante. (o_-)
int baseVarianteCero(int sid) {
    uint m = desc[sid];
    return int(push.descBase) + int(m & 0xFFFFFFu) * U_EST;
}

// Port de `LightDataAccess.compute` + `getLightmap`/`packAO`. (o_-)
CW leerCelda(int gx, int gy, int gz) {
    uint v = inp[celda(gx, gy, gz)];
    uint sid = v & 0xFFFFFFu;
    int sky = int((v >> 24u) & 15u);
    int bl = int((v >> 28u) & 15u);
    int b = baseVarianteCero(int(sid));
    uint h = desc[b];
    uint h1 = desc[b + 1u];
    CW c;
    c.em = ((h & 8u) != 0u) ? 1 : 0;
    c.op = ((h & 16u) != 0u) ? 1 : 0;
    c.fo = ((h & 32u) != 0u) ? 1 : 0;
    int lu = int((h >> 8u) & 15u);
    if (c.fo != 0 && lu == 0) {
        bl = 0;
        sky = 0;
    }
    if (lu > bl) {
        bl = lu;
    }
    c.lm = (bl << 4) | (sky << 20);
    c.ao = float(h1 & 0xFFFu) * (1.0 / 2048.0);
    return c;
}

int minNZ(int a, int b) {
    if (a == 0) {
        return b;
    }
    if (b == 0) {
        return a;
    }
    return min(a, b);
}

// Port literal de `AoFaceData.calculateCornerBrightness`. (o_-)
int calcCorner(int a, int b, int c, int d, int aem, int bem, int cem, int dem) {
    if (a == 0 || b == 0 || c == 0 || d == 0) {
        int mn = minNZ(minNZ(a, b), minNZ(c, d));
        a = max(a, mn);
        b = max(b, mn);
        c = max(c, mn);
        d = max(d, mn);
    }
    if (aem != 0) {
        a = FULL_BRIGHT;
    }
    if (bem != 0) {
        b = FULL_BRIGHT;
    }
    if (cem != 0) {
        c = FULL_BRIGHT;
    }
    if (dem != 0) {
        d = FULL_BRIGHT;
    }
    return ((a + b + c + d) >> 2) & 0xFF00FF;
}

CW esquinaDeCara(CW ea, CW eb, int ox, int oy, int oz, int la, int lb) {
    if (ea.op != 0 && eb.op != 0) {
        return eb;
    }
    ivec3 da = DIR[la];
    ivec3 db = DIR[lb];
    return leerCelda(ox + da.x + db.x, oy + da.y + db.y, oz + da.z + db.z);
}

// Port de `Vertice16.pack` sobre 4 uints. (o_-)
void pon(inout uint w[4], int offset, int width, uint value) {
    int idx = offset >> 5;
    int bit = offset & 31;
    uint mask = (1u << uint(width)) - 1u;
    w[idx] = (w[idx] & ~(mask << uint(bit))) | ((value & mask) << uint(bit));
    if (bit + width > 32) {
        int resto = bit + width - 32;
        uint mask2 = (1u << uint(resto)) - 1u;
        w[idx + 1] = (w[idx + 1] & ~mask2) | ((value & mask) >> uint(32 - bit));
    }
}

// [DELTA] TAMIZ T7 FORMAS (2026-12-26): mascara de caras visibles del bloque local (bits 0..5 =
// Direction.ordinal visible; calculada en CPU con `BlockRenderer.shouldRenderFace`). (o_-)
uint mascaraPropia(uint bIdx) {
    uint w = inp[int(push.maskBase) + int(bIdx >> 2u)];
    return (w >> ((bIdx & 3u) * 8u)) & 0x3Fu;
}

int cuant(float v, int maxv) {
    int q = int(floor(v + 0.5));
    if (q < 0) {
        return 0;
    }
    return min(q, maxv);
}

// [DELTA] TAMIZ T6-B MULTI-CAPA (2026-12-26): un job emite capa A (opaco) y capa B
// (TRANSLUCENT). `push.flags` bit1 = dobleCapa; la capa la elige el terType del estado
// (u[0] bits 18..20 == 3). Contadores: A = ctr[base]/+1, B = ctr[base+2]/+3; salida B en
// salidaBase + maxQuads*16. (o_-)
bool esCapaB(uint h) {
    return ((push.flags & 2u) != 0u) && (((h >> 18u) & 7u) == 3u);
}

// [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): el liquido de un estado plantilla+fluido es agua
// (TRANSLUCENT) y va a la capa B cuando el job es de doble capa; el liquido puro usa su terType.
// (o_-)
bool esCapaBFluido(uint h) {
    if ((h & (1u << 28u)) != 0u) {
        return (push.flags & 2u) != 0u;
    }
    return esCapaB(h);
}

void escribirQuad(uint verts[16], bool capaB) {
    uint baseCtr = push.ctrBase + (capaB ? 2u : 0u);
    uint q = atomicAdd(ctr[baseCtr], 1u);
    if (q >= push.maxQuads) {
        atomicOr(ctr[baseCtr + 1u], 1u);
        return;
    }
    uint ob = push.salidaBase + (capaB ? push.maxQuads * 16u : 0u) + q * 16u;
    for (int i = 0; i < 16; i++) {
        outv[ob + uint(i)] = verts[i];
    }
}

// ============================================================================
// [DELTA] TAMIZ T5 PLANTILLAS (2026-12-26): luz/AO de quads NO-cubo (port de
// `SmoothLightPipeline.applyNonParallelFace` + `AoFaceData` + `AoNeighborInfo` y
// `FlatLightPipeline`), y emision de las plantillas (11 uints por quad). (o_-)
// ============================================================================

// Port de `AoFaceData.initLightData` (offset = cara exterior true / celda propia false). (o_-)
void caraDatos(int ox, int oy, int oz, int d, bool offset, out int lmOut[4], out float aoOut[4]) {
    int cx = ox + (offset ? DIR[d].x : 0);
    int cy = oy + (offset ? DIR[d].y : 0);
    int cz = oz + (offset ? DIR[d].z : 0);
    CW e = leerCelda(cx, cy, cz);
    int olm;
    int oem;
    if (offset && e.fo != 0) {
        CW o = leerCelda(ox, oy, oz);
        olm = o.lm;
        oem = o.em;
    } else {
        olm = e.lm;
        oem = e.em;
    }
    float oao = e.ao;
    int l0 = LAT[d][0];
    int l1 = LAT[d][1];
    int l2 = LAT[d][2];
    int l3 = LAT[d][3];
    ivec3 d0 = DIR[l0];
    ivec3 d1 = DIR[l1];
    ivec3 d2 = DIR[l2];
    ivec3 d3 = DIR[l3];
    CW e0 = leerCelda(cx + d0.x, cy + d0.y, cz + d0.z);
    CW e1 = leerCelda(cx + d1.x, cy + d1.y, cz + d1.z);
    CW e2 = leerCelda(cx + d2.x, cy + d2.y, cz + d2.z);
    CW e3 = leerCelda(cx + d3.x, cy + d3.y, cz + d3.z);
    // [DELTA] TAMIZ T6-B (2026-12-26): la regla de `AoFaceData.initLightData` es ASIMETRICA:
    // c0 = e1, c1 = e1, c2 = e3, c3 = e3 cuando ambas aristas son op (antes se devolvia siempre
    // la segunda => c1/c3 mal si las dos aristas op tienen datos distintos, p.ej. agua+terreno). (o_-)
    CW c0 = (e0.op != 0 && e1.op != 0) ? e1
            : leerCelda(cx + d0.x + d1.x, cy + d0.y + d1.y, cz + d0.z + d1.z);
    CW c1 = (e1.op != 0 && e2.op != 0) ? e1
            : leerCelda(cx + d1.x + d2.x, cy + d1.y + d2.y, cz + d1.z + d2.z);
    CW c2 = (e2.op != 0 && e3.op != 0) ? e3
            : leerCelda(cx + d2.x + d3.x, cy + d2.y + d3.y, cz + d2.z + d3.z);
    CW c3 = (e3.op != 0 && e0.op != 0) ? e3
            : leerCelda(cx + d3.x + d0.x, cy + d3.y + d0.y, cz + d3.z + d0.z);
    lmOut[0] = calcCorner(e0.lm, e1.lm, c0.lm, olm, e0.em, e1.em, c0.em, oem);
    lmOut[1] = calcCorner(e1.lm, e2.lm, c1.lm, olm, e1.em, e2.em, c1.em, oem);
    lmOut[2] = calcCorner(e2.lm, e3.lm, c2.lm, olm, e2.em, e3.em, c2.em, oem);
    lmOut[3] = calcCorner(e3.lm, e0.lm, c3.lm, olm, e3.em, e0.em, c3.em, oem);
    aoOut[0] = (e0.ao + e1.ao + c0.ao + oao) * 0.25;
    aoOut[1] = (e1.ao + e2.ao + c1.ao + oao) * 0.25;
    aoOut[2] = (e2.ao + e3.ao + c2.ao + oao) * 0.25;
    aoOut[3] = (e3.ao + e0.ao + c3.ao + oao) * 0.25;
}

// Port de `AoNeighborInfo.calculateCornerWeights` (bilineal) por direccion. (o_-)
void pesosCara(int d, float x, float y, float z, out float w[4]) {
    float u;
    float v;
    if (d == 0) {          // DOWN
        u = 1.0 - x;
        v = z;
    } else if (d == 1) {   // UP
        u = 1.0 - x;
        v = 1.0 - z;
    } else if (d == 2) {   // NORTH
        u = x;
        v = y;
    } else if (d == 3) {   // SOUTH
        u = 1.0 - x;
        v = y;
    } else if (d == 4) {   // WEST
        u = 1.0 - z;
        v = y;
    } else {               // EAST
        u = z;
        v = y;
    }
    w[0] = u * v;
    w[1] = u * (1.0 - v);
    w[2] = (1.0 - u) * (1.0 - v);
    w[3] = (1.0 - u) * v;
}

// Port de `AoNeighborInfo.getDepth` por direccion. (o_-)
float profCara(int d, float x, float y, float z) {
    if (d == 0) {
        return y;
    } else if (d == 1) {
        return 1.0 - y;
    } else if (d == 2) {
        return z;
    } else if (d == 3) {
        return 1.0 - z;
    } else if (d == 4) {
        return x;
    }
    return 1.0 - x;
}

float mezclaSl(in int lm[4], in float w[4]) {
    float s = 0.0;
    for (int c = 0; c < 4; c++) {
        s += float((lm[c] >> 16) & 255) * w[c];
    }
    return s;
}

float mezclaBl(in int lm[4], in float w[4]) {
    float s = 0.0;
    for (int c = 0; c < 4; c++) {
        s += float(lm[c] & 255) * w[c];
    }
    return s;
}

float mezclaAo(in float ao[4], in float w[4]) {
    float s = 0.0;
    for (int c = 0; c < 4; c++) {
        s += ao[c] * w[c];
    }
    return s;
}

void emitirPlantillas(int gx, int gy, int gz, int lx, int ly, int lz, int base, uint h,
        bool usaAO, int material, int wave, uint propia,
        float tr, float tg, float tb) {
    uint u3 = desc[base + 3u];
    uint pBase = u3 & 0xFFFFFFu;
    uint pCount = u3 >> 24u;
    bool upper = (h & (1u << 29u)) != 0u;
    // [DELTA] TAMIZ T5 OFFSET (2026-12-26): jitter de `OffsetType.XZ` por posicion del bloque
    // (`Mth.getSeed(x, 0, z)` en precision 32 bits: solo cuentan los bits bajos tras >> 16).
    // Mismo orden float que Java: a = n/15; (a*0.5 - 0.25); clamp a [-maxH, maxH]. (o_-)
    int offMode = int((h >> 30u) & 3u);
    float offX = 0.0;
    float offY = 0.0;
    float offZ = 0.0;
    if (offMode != 0) {
        float maxH = uintBitsToFloat(desc[base + 4u]);
        uint sx = uint(push.worldX + lx) * 3129871u;
        uint sz = uint(push.worldZ + lz) * 116129781u;
        uint s0 = sx ^ sz;
        uint r = (s0 * s0) * 42317861u + s0 * 11u;
        float aX = float((r >> 16u) & 15u) / 15.0;
        float aZ = float((r >> 24u) & 15u) / 15.0;
        offX = clamp(aX * 0.5 - 0.25, -maxH, maxH);
        offZ = clamp(aZ * 0.5 - 0.25, -maxH, maxH);
        if (offMode == 2) {
            // OffsetType.XYZ: el nibble de Y son los bits 4..7 del seed (bits 20..23 de `r`).
            float maxV = uintBitsToFloat(desc[base + 5u]);
            float aY = float((r >> 20u) & 15u) / 15.0;
            offY = (aY - 1.0) * maxV;
        }
    }
    float baseX = float(lx) + offX;
    float baseY = float(ly) + offY;
    float baseZ = float(lz) + offZ;
    for (uint qi = 0u; qi < pCount; qi++) {
        uint tb0 = pBase + qi * 19u;
        uint f0 = desc[tb0];
        int dirQ = int(f0 & 7u);
        int cullDir = int((f0 >> 3u) & 7u);
        bool tinted = ((f0 >> 6u) & 1u) != 0u;
        bool shadeB = ((f0 >> 7u) & 1u) != 0u;
        // [DELTA] TAMIZ T7 FORMAS (2026-12-26): el culling lo decide la mascara exacta de la CPU
        // (`shouldRenderFace`): quads con cullface d se dibujan si la cara d es visible. (o_-)
        if (cullDir < 6 && ((propia >> uint(cullDir)) & 1u) == 0u) {
            continue;
        }
        float px[4];
        float py[4];
        float pz[4];
        int quv[4];
        for (int k = 0; k < 4; k++) {
            int pb = int(tb0 + 3u + uint(k) * 3u);
            px[k] = uintBitsToFloat(desc[pb]);
            py[k] = uintBitsToFloat(desc[pb + 1]);
            pz[k] = uintBitsToFloat(desc[pb + 2]);
            quv[k] = int(desc[tb0 + 15u + uint(k)]);
        }
        int lmK[4];
        float brK[4];
        if (usaAO) {
            int lmF[4];
            float aoF[4];
            int lmT[4];
            float aoT[4];
            caraDatos(gx, gy, gz, dirQ, false, lmF, aoF);
            caraDatos(gx, gy, gz, dirQ, true, lmT, aoT);
            for (int k = 0; k < 4; k++) {
                float fx = clamp(px[k], 0.0, 1.0);
                float fy = clamp(py[k], 0.0, 1.0);
                float fz = clamp(pz[k], 0.0, 1.0);
                float w[4];
                pesosCara(dirQ, fx, fy, fz, w);
                float depth = profCara(dirQ, fx, fy, fz);
                float sl;
                float bl;
                float ao;
                if (abs(depth) < 1e-5) {
                    sl = mezclaSl(lmT, w);
                    bl = mezclaBl(lmT, w);
                    ao = mezclaAo(aoT, w);
                } else if (abs(1.0 - depth) < 1e-5) {
                    sl = mezclaSl(lmF, w);
                    bl = mezclaBl(lmF, w);
                    ao = mezclaAo(aoF, w);
                } else {
                    float slF = mezclaSl(lmF, w);
                    float blF = mezclaBl(lmF, w);
                    float aoFm = mezclaAo(aoF, w);
                    float slT = mezclaSl(lmT, w);
                    float blT = mezclaBl(lmT, w);
                    float aoTm = mezclaAo(aoT, w);
                    sl = slF * depth + slT * (1.0 - depth);
                    bl = blF * depth + blT * (1.0 - depth);
                    ao = aoFm * depth + aoTm * (1.0 - depth);
                }
                lmK[k] = ((int(sl) & 255) << 16) | (int(bl) & 255);
                brK[k] = ao;
            }
        } else {
            CW orig = leerCelda(gx, gy, gz);
            int lmf;
            if (cullDir < 6) {
                if (orig.em != 0) {
                    lmf = FULL_BRIGHT;
                } else {
                    ivec3 cd = DIR[cullDir];
                    lmf = leerCelda(gx + cd.x, gy + cd.y, gz + cd.z).lm;
                }
            } else {
                lmf = (orig.em != 0) ? FULL_BRIGHT : orig.lm;
            }
            for (int k = 0; k < 4; k++) {
                lmK[k] = lmf;
                brK[k] = 1.0;
            }
        }
        float shade = shadeB ? SHADE[dirQ] : 1.0;
        for (int k = 0; k < 4; k++) {
            brK[k] *= shade;
        }
        // `QuadUtils.getIterationStartIdx`: 3 = recorrido invertido (anisotropia). (o_-)
        int inicio = 0;
        float ao00_11 = brK[0] + brK[2];
        float ao10_01 = brK[1] + brK[3];
        if (ao00_11 > ao10_01) {
            inicio = 0;
        } else if (ao00_11 < ao10_01) {
            inicio = 3;
        } else if ((lmK[0] + lmK[2]) >= (lmK[1] + lmK[3])) {
            inicio = 3;
        } else {
            inicio = 0;
        }
        uint qc = desc[tb0 + 1u];
        float qr = float(qc & 255u) * (1.0 / 255.0);
        float qg = float((qc >> 8u) & 255u) * (1.0 / 255.0);
        float qb = float((qc >> 16u) & 255u) * (1.0 / 255.0);
        uint mid = desc[tb0 + 2u];
        int qmu = int(mid & 1023u);
        int qmv = int((mid >> 10u) & 1023u);
        uint verts[16];
        for (int kk = 0; kk < 4; kk++) {
            int k = (inicio + kk) & 3;
            float br = brK[k];
            float r = qr * br * (tinted ? tr : 1.0);
            float g = qg * br * (tinted ? tg : 1.0);
            float b = qb * br * (tinted ? tb : 1.0);
            int ir = int(r * 255.0) & 255;
            int ig = int(g * 255.0) & 255;
            int ib = int(b * 255.0) & 255;
            int r5 = cuant(float(ir) / 255.0 * 31.0, 31);
            int g6 = cuant(float(ig) / 255.0 * 63.0, 63);
            int b5 = cuant(float(ib) / 255.0 * 31.0, 31);
            int lm = lmK[k];
            int sl = (lm >> 16) & 255;
            int bl = lm & 255;
            int light = (sl << 16) | bl;
            light = (light & ~15) | wave;
            int heightNibble = sl & 15;
            float localHeight = (baseY + py[k]) - float(ly);
            if (wave != 0) {
                float wt = upper ? (1.0 + localHeight) * 0.5 : localHeight;
                wt = clamp(wt, 0.0, 1.0);
                heightNibble = int(floor(wt * 15.0 + 0.5));
                light = (light & ~0xF0000) | (heightNibble << 16);
            }
            int blockL = (light >> 4) & 15;
            int skyL = (light >> 20) & 15;
            int qu = quv[k] & 4095;
            int qv = (quv[k] >> 12) & 4095;
            uint wv[4] = uint[4](0u, 0u, 0u, 0u);
            pon(wv, 0, 12, uint(cuant((baseX + px[k]) * 128.0, 4095)));
            pon(wv, 12, 12, uint(cuant((baseY + py[k]) * 128.0, 4095)));
            pon(wv, 24, 12, uint(cuant((baseZ + pz[k]) * 128.0, 4095)));
            pon(wv, 36, 4, uint(blockL));
            pon(wv, 40, 4, uint(skyL));
            pon(wv, 44, 4, uint(wave));
            pon(wv, 48, 4, uint(heightNibble));
            pon(wv, 52, 5, uint(r5));
            pon(wv, 57, 6, uint(g6));
            pon(wv, 63, 5, uint(b5));
            pon(wv, 68, 12, uint(qu));
            pon(wv, 80, 12, uint(qv));
            pon(wv, 92, 10, uint(qmu));
            pon(wv, 102, 10, uint(qmv));
            pon(wv, 112, 2, uint(material));
            verts[kk * 4] = wv[0];
            verts[kk * 4 + 1] = wv[1];
            verts[kk * 4 + 2] = wv[2];
            verts[kk * 4 + 3] = wv[3];
        }
        escribirQuad(verts, esCapaB(h));
    }
}


// ============================================================================
// [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): liquido puro en compute (port literal de
// `LiquidRenderer.tessellate` + `FlowingFluid.getFlow`). Lee del descriptor u[6..23] y de los
// vecinos u[6]/u[7], la tabla SIN de `Mth.sin/cos` en `push.senoBase`, y hace el flujo en double
// (`atan2`/normalize) para paridad con la CPU. (o_-)
// ============================================================================

const ivec3 HORIZ[4] = ivec3[4](
        ivec3(0, 0, -1), ivec3(1, 0, 0), ivec3(0, 0, 1), ivec3(-1, 0, 0)); // N, E, S, W
const int HDIR[4] = int[4](2, 5, 3, 4); // ordinal de Direction: NORTH, EAST, SOUTH, WEST

int sidFl(int gx, int gy, int gz) {
    return int(inp[celda(gx, gy, gz)] & 0xFFFFFFu);
}

int baseFl(int sid) {
    return baseVarianteCero(sid);
}

uint grupoFl(int sid) {
    return desc[baseFl(sid) + 64u];
}

float altFl(int sid) {
    return uintBitsToFloat(desc[baseFl(sid) + 67u]);
}

uint vecFl(int sid) {
    return desc[baseFl(sid) + 65u];
}

float senoMth(float f) {
    int idx = int(f * 10430.378) & 65535;
    return uintBitsToFloat(desc[int(push.senoBase) + idx]);
}

float cosMth(float f) {
    int idx = int(f * 10430.378 + 16384.0) & 65535;
    return uintBitsToFloat(desc[int(push.senoBase) + idx]);
}

float alturaFl(int gx, int gy, int gz, uint g) {
    int sid = sidFl(gx, gy, gz);
    if (grupoFl(sid) == g) {
        int sidArriba = sidFl(gx, gy + 1, gz);
        return (grupoFl(sidArriba) == g) ? 1.0 : altFl(sid);
    }
    return ((vecFl(sid) & 2u) != 0u) ? -1.0 : 0.0;
}

float promAlturaFl(int gx, int gy, int gz, uint g, float fSelf, float gLado, float hEsq) {
    if (!(hEsq >= 1.0) && !(gLado >= 1.0)) {
        float wh = 0.0;
        float w = 0.0;
        if (hEsq > 0.0 || gLado > 0.0) {
            float i = alturaFl(gx, gy, gz, g);
            if (i >= 1.0) {
                return 1.0;
            }
            if (i >= 0.8) {
                wh += i * 10.0;
                w += 10.0;
            } else if (i >= 0.0) {
                wh += i;
                w += 1.0;
            }
        }
        if (fSelf >= 0.8) {
            wh += fSelf * 10.0;
            w += 10.0;
        } else if (fSelf >= 0.0) {
            wh += fSelf;
            w += 1.0;
        }
        if (hEsq >= 0.8) {
            wh += hEsq * 10.0;
            w += 10.0;
        } else if (hEsq >= 0.0) {
            wh += hEsq;
            w += 1.0;
        }
        if (gLado >= 0.8) {
            wh += gLado * 10.0;
            w += 10.0;
        } else if (gLado >= 0.0) {
            wh += gLado;
            w += 1.0;
        }
        return wh / w;
    }
    return 1.0;
}

bool caraSolidaFl(int gx, int gy, int gz, int dir, uint g) {
    int sid = sidFl(gx, gy, gz);
    if (grupoFl(sid) == g) {
        return false;
    }
    if (dir == 1) {
        return true;
    }
    uint v = vecFl(sid);
    if ((v & 8u) != 0u) {
        return false;
    }
    return ((v >> uint(4 + dir)) & 1u) != 0u;
}

// [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): Vec3.normalize en double SIN sqrt(double) (SPIR-V
// no lo da): estimacion con inversesqrt(float) + 3 Newton en double. (o_-)
dvec3 normalizarFl(dvec3 v) {
    double l2 = v.x * v.x + v.y * v.y + v.z * v.z;
    float lf = float(l2);
    double y = double(inversesqrt(max(lf, 1.0e-30)));
    y = y * (1.5 - 0.5 * l2 * y * y);
    y = y * (1.5 - 0.5 * l2 * y * y);
    y = y * (1.5 - 0.5 * l2 * y * y);
    double len = l2 * y;
    if (len < 1.0e-4) {
        return dvec3(0.0, 0.0, 0.0);
    }
    return dvec3(v.x / len, v.y / len, v.z / len);
}

// [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): port literal de Mth.fastInvSqrt (bits de double con
// int64) y Mth.atan2 (LUT ASIN/COS de 257 doubles en el SSBO tras la tabla SIN). (o_-)
double fastInvSqrtMth(double x) {
    double d0 = 0.5 * x;
    int64_t i = doubleBitsToInt64(x);
    i = 6910469410427058090l - (i >> 1);
    x = int64BitsToDouble(i);
    return x * (1.5 - d0 * x * x);
}

double lutDobleMth(int baseIdx, int i) {
    uint lo = desc[uint(baseIdx + i * 2)];
    uint hi = desc[uint(baseIdx + i * 2 + 1)];
    int64_t bits = int64_t(lo) | (int64_t(hi) << 32);
    return int64BitsToDouble(bits);
}

double mthAtan2(double py, double px) {
    double y = py;
    double x = px;
    double d0 = x * x + y * y;
    if (isnan(d0)) {
        return d0;
    }
    bool flag = y < 0.0lf;
    if (flag) {
        y = -y;
    }
    bool flag1 = x < 0.0lf;
    if (flag1) {
        x = -x;
    }
    bool flag2 = y > x;
    if (flag2) {
        double t = x;
        x = y;
        y = t;
    }
    double d9 = fastInvSqrtMth(d0);
    x *= d9;
    y *= d9;
    double d2 = 17592186044416.0lf + y;
    int i = int(doubleBitsToInt64(d2));
    int asinBase = int(push.senoBase) + 65536;
    double d3 = lutDobleMth(asinBase, i);
    double d4 = lutDobleMth(asinBase + 514, i);
    double d5 = d2 - 17592186044416.0lf;
    double d6 = y * d4 - x * d5;
    double d7 = (6.0lf + d6 * d6) * d6 * 0.16666666666666666lf;
    double d8 = d3 + d7;
    if (flag2) {
        d8 = 1.5707963267948966lf - d8;
    }
    if (flag1) {
        d8 = 3.141592653589793lf - d8;
    }
    if (flag) {
        d8 = -d8;
    }
    return d8;
}

dvec3 flujoFl(int gx, int gy, int gz, uint g, float ownH, bool falling) {
    double d0 = 0.0;
    double d1 = 0.0;
    for (int k = 0; k < 4; k++) {
        int nx = gx + HORIZ[k].x;
        int nz = gz + HORIZ[k].z;
        int sid = sidFl(nx, gy, nz);
        uint ng = grupoFl(sid);
        if (ng == 0u || ng == g) {
            float f = (ng == g) ? altFl(sid) : 0.0;
            float f1 = 0.0;
            if (f == 0.0) {
                if ((vecFl(sid) & 1u) == 0u) {
                    int bid = sidFl(nx, gy - 1, nz);
                    uint bg = grupoFl(bid);
                    if (bg == 0u || bg == g) {
                        float fb = (bg == g) ? altFl(bid) : 0.0;
                        if (fb > 0.0) {
                            f1 = ownH - (fb - 0.8888889);
                        }
                    }
                }
            } else if (f > 0.0) {
                f1 = ownH - f;
            }
            if (f1 != 0.0) {
                d0 += double(float(HORIZ[k].x) * f1);
                d1 += double(float(HORIZ[k].z) * f1);
            }
        }
    }
    dvec3 v = dvec3(d0, 0.0, d1);
    if (falling) {
        for (int k = 0; k < 4; k++) {
            int nx = gx + HORIZ[k].x;
            int nz = gz + HORIZ[k].z;
            if (caraSolidaFl(nx, gy, nz, HDIR[k], g)
                    || caraSolidaFl(nx, gy + 1, nz, HDIR[k], g)) {
                v = normalizarFl(v);
                v.y += -6.0;
                break;
            }
        }
    }
    return normalizarFl(v);
}

void luzNoParalelaFl(int gx, int gy, int gz, int dir, float fx, float fy, float fz,
        bool usaAO, out int lmo, out float aoo) {
    if (!usaAO) {
        CW orig = leerCelda(gx, gy, gz);
        lmo = (orig.em != 0) ? 0xF000F0 : orig.lm;
        aoo = 1.0;
        return;
    }
    float cx = clamp(fx, 0.0, 1.0);
    float cy = clamp(fy, 0.0, 1.0);
    float cz = clamp(fz, 0.0, 1.0);
    int lmF[4];
    float aoF[4];
    int lmT[4];
    float aoT[4];
    caraDatos(gx, gy, gz, dir, false, lmF, aoF);
    caraDatos(gx, gy, gz, dir, true, lmT, aoT);
    float w[4];
    pesosCara(dir, cx, cy, cz, w);
    float depth = profCara(dir, cx, cy, cz);
    float sl;
    float bl;
    if (abs(depth) < 1e-5) {
        sl = mezclaSl(lmT, w);
        bl = mezclaBl(lmT, w);
        aoo = mezclaAo(aoT, w);
    } else if (abs(1.0 - depth) < 1e-5) {
        sl = mezclaSl(lmF, w);
        bl = mezclaBl(lmF, w);
        aoo = mezclaAo(aoF, w);
    } else {
        float slF = mezclaSl(lmF, w);
        float blF = mezclaBl(lmF, w);
        float aoFm = mezclaAo(aoF, w);
        float slT = mezclaSl(lmT, w);
        float blT = mezclaBl(lmT, w);
        float aoTm = mezclaAo(aoT, w);
        sl = slF * depth + slT * (1.0 - depth);
        bl = blF * depth + blT * (1.0 - depth);
        aoo = aoFm * depth + aoTm * (1.0 - depth);
    }
    lmo = ((int(sl) & 255) << 16) | (int(bl) & 255);
}

void emitirQuadFl(int lx, int ly, int lz,
        float qx[4], float qy[4], float qz[4],
        float qu[4], float qv[4],
        int lmK[4], float aoK[4], bool usaAO, int dirLuz,
        float tr, float tg, float tb, int material, bool flip, bool capaB) {
    float ao00_11 = aoK[0] + aoK[2];
    float ao10_01 = aoK[1] + aoK[3];
    int inicio = (ao00_11 >= ao10_01) ? 0 : 3;
    float shade = SHADE[dirLuz];
    float minU = qu[0];
    float maxU = qu[0];
    float minV = qv[0];
    float maxV = qv[0];
    for (int k = 1; k < 4; k++) {
        minU = min(minU, qu[k]);
        maxU = max(maxU, qu[k]);
        minV = min(minV, qv[k]);
        maxV = max(maxV, qv[k]);
    }
    float midU = (minU + maxU) * 0.5;
    float midV = (minV + maxV) * 0.5;
    int qmu = cuant(midU * 1023.0, 1023);
    int qmv = cuant(midV * 1023.0, 1023);
    uint verts[16];
    for (int kk = 0; kk < 4; kk++) {
        int k = flip ? ((inicio - kk) & 3) : ((inicio + kk) & 3);
        int lm = lmK[k];
        int sl8 = (lm >> 16) & 255;
        int bl8 = lm & 255;
        int light = (sl8 << 16) | bl8;
        int blockL = (light >> 4) & 15;
        int skyL = (light >> 20) & 15;
        int waveL = light & 15;
        int heightL = (light >> 16) & 15;
        float br = (usaAO ? aoK[k] : 1.0) * shade;
        float r = tr * br;
        float g = tg * br;
        float b = tb * br;
        int ir = int(r * 255.0) & 255;
        int ig = int(g * 255.0) & 255;
        int ib = int(b * 255.0) & 255;
        int r5 = cuant(float(ir) / 255.0 * 31.0, 31);
        int g6 = cuant(float(ig) / 255.0 * 63.0, 63);
        int b5 = cuant(float(ib) / 255.0 * 31.0, 31);
        int quq = cuant(qu[k] * 4095.0, 4095);
        int qvq = cuant(qv[k] * 4095.0, 4095);
        uint wv[4] = uint[4](0u, 0u, 0u, 0u);
        pon(wv, 0, 12, uint(cuant((float(lx) + qx[k]) * 128.0, 4095)));
        pon(wv, 12, 12, uint(cuant((float(ly) + qy[k]) * 128.0, 4095)));
        pon(wv, 24, 12, uint(cuant((float(lz) + qz[k]) * 128.0, 4095)));
        pon(wv, 36, 4, uint(blockL));
        pon(wv, 40, 4, uint(skyL));
        pon(wv, 44, 4, uint(waveL));
        pon(wv, 48, 4, uint(heightL));
        pon(wv, 52, 5, uint(r5));
        pon(wv, 57, 6, uint(g6));
        pon(wv, 63, 5, uint(b5));
        pon(wv, 68, 12, uint(quq));
        pon(wv, 80, 12, uint(qvq));
        pon(wv, 92, 10, uint(qmu));
        pon(wv, 102, 10, uint(qmv));
        pon(wv, 112, 2, uint(material));
        verts[kk * 4] = wv[0];
        verts[kk * 4 + 1] = wv[1];
        verts[kk * 4 + 2] = wv[2];
        verts[kk * 4 + 3] = wv[3];
    }
    escribirQuad(verts, capaB);
}

void emitirFluidos(int gx, int gy, int gz, int lx, int ly, int lz, int base, uint h,
        bool usaAO, int material, float tr, float tg, float tb) {
    uint g = desc[base + 64u];
    if (g == 0u) {
        return;
    }
    float ownH = uintBitsToFloat(desc[base + 67u]);
    bool falling = (desc[base + 66u] & 1u) != 0u;
    // [DELTA] TAMIZ T7 FORMAS (2026-12-26): visibilidad de cada cara del liquido decidida por la
    // CPU (`LiquidRenderer.tessellate` con `isFaceOccludedByState` exacto, incluidas formas de
    // oclusion parciales como una losa top bajo el agua). Bits 0..5 = Direction.ordinal, bit 6 =
    // cara UP trasera. (o_-)
    uint bIdxF = uint(lx + 16 * (ly + 16 * lz));
    uint mf = (inp[int(push.maskFluidoBase) + int(bIdxF >> 2u)] >> ((bIdxF & 3u) * 8u)) & 0x7Fu;
    if (mf == 0u) {
        return;
    }
    bool rUf = (mf & 2u) != 0u;
    bool rDf = (mf & 1u) != 0u;

    float sU0 = uintBitsToFloat(desc[base + 68u]);
    float sU1 = uintBitsToFloat(desc[base + 69u]);
    float sV0 = uintBitsToFloat(desc[base + 70u]);
    float sV1 = uintBitsToFloat(desc[base + 71u]);
    float fU0 = uintBitsToFloat(desc[base + 72u]);
    float fU1 = uintBitsToFloat(desc[base + 73u]);
    float fV0 = uintBitsToFloat(desc[base + 74u]);
    float fV1 = uintBitsToFloat(desc[base + 75u]);
    float oU0 = uintBitsToFloat(desc[base + 76u]);
    float oU1 = uintBitsToFloat(desc[base + 77u]);
    float oV0 = uintBitsToFloat(desc[base + 78u]);
    float oV1 = uintBitsToFloat(desc[base + 79u]);
    float shrink = uintBitsToFloat(desc[base + 80u]);
    bool tieneOverlay = (desc[base + 81u] & 1u) != 0u;

    float hSelf = alturaFl(gx, gy, gz, g);
    float nw;
    float ne;
    float se;
    float sw;
    if (hSelf >= 1.0) {
        nw = 1.0;
        ne = 1.0;
        se = 1.0;
        sw = 1.0;
    } else {
        float s = alturaFl(gx, gy, gz - 1, g);
        float t = alturaFl(gx, gy, gz + 1, g);
        float u = alturaFl(gx + 1, gy, gz, g);
        float v = alturaFl(gx - 1, gy, gz, g);
        ne = promAlturaFl(gx + 1, gy, gz - 1, g, hSelf, s, u);
        nw = promAlturaFl(gx - 1, gy, gz - 1, g, hSelf, s, v);
        se = promAlturaFl(gx + 1, gy, gz + 1, g, hSelf, t, u);
        sw = promAlturaFl(gx - 1, gy, gz + 1, g, hSelf, t, v);
    }
    float yBase = rDf ? 0.001 : 0.0;
    bool capaB = esCapaBFluido(h);

    if (rUf) {
        nw -= 0.001;
        sw -= 0.001;
        se -= 0.001;
        ne -= 0.001;
        dvec3 fl = flujoFl(gx, gy, gz, g, ownH, falling);
        float qu[4];
        float qv[4];
        if (fl.x == 0.0 && fl.z == 0.0) {
            float u0 = sU0 + (sU1 - sU0) * 0.0;
            float v0 = sV0 + (sV1 - sV0) * 0.0;
            float u1 = u0;
            float v1 = sV0 + (sV1 - sV0) * 1.0;
            float u2 = sU0 + (sU1 - sU0) * 1.0;
            float v2 = v1;
            float u3 = u2;
            float v3 = v0;
            qu[0] = u0;
            qv[0] = v0;
            qu[1] = u1;
            qv[1] = v1;
            qu[2] = u2;
            qv[2] = v2;
            qu[3] = u3;
            qv[3] = v3;
        } else {
            // [DELTA] TAMIZ T6 FLUIDOS (2026-12-26): Mth.atan2 exacto (no Math.atan2: difieren
            // hasta ~8e-6 y el UV de flujo cambia). (o_-)
            float ah = float(mthAtan2(fl.z, fl.x)) - 1.5707964;
            float ai = senoMth(ah) * 0.25;
            float aj = cosMth(ah) * 0.25;
            qu[0] = fU0 + (fU1 - fU0) * (0.5 + (-aj - ai));
            qv[0] = fV0 + (fV1 - fV0) * (0.5 - aj + ai);
            qu[1] = fU0 + (fU1 - fU0) * (0.5 - aj + ai);
            qv[1] = fV0 + (fV1 - fV0) * (0.5 + aj + ai);
            qu[2] = fU0 + (fU1 - fU0) * (0.5 + aj + ai);
            qv[2] = fV0 + (fV1 - fV0) * (0.5 + (aj - ai));
            qu[3] = fU0 + (fU1 - fU0) * (0.5 + (aj - ai));
            qv[3] = fV0 + (fV1 - fV0) * (0.5 + (-aj - ai));
        }
        float uA = (qu[0] + qu[1] + qu[2] + qu[3]) / 4.0;
        float vA = (qv[0] + qv[1] + qv[2] + qv[3]) / 4.0;
        for (int k = 0; k < 4; k++) {
            qu[k] = qu[k] + shrink * (uA - qu[k]);
            qv[k] = qv[k] + shrink * (vA - qv[k]);
        }
        float qx[4] = float[4](0.0, 0.0, 1.0, 1.0);
        float qy[4] = float[4](nw, sw, se, ne);
        float qz[4] = float[4](0.0, 1.0, 1.0, 0.0);
        int lmK[4];
        float aoK[4];
        for (int k = 0; k < 4; k++) {
            int lmt;
            float aot;
            luzNoParalelaFl(gx, gy, gz, 1, qx[k], qy[k], qz[k], usaAO, lmt, aot);
            lmK[k] = lmt;
            aoK[k] = aot;
        }
        emitirQuadFl(lx, ly, lz, qx, qy, qz, qu, qv, lmK, aoK, usaAO, 1,
                tr, tg, tb, material, false, capaB);
        if ((mf & 64u) != 0u) {
            emitirQuadFl(lx, ly, lz, qx, qy, qz, qu, qv, lmK, aoK, usaAO, 1,
                    tr, tg, tb, material, true, capaB);
        }
    }

    if (rDf) {
        float qu[4] = float[4](sU0, sU0, sU1, sU1);
        float qv[4] = float[4](sV1, sV0, sV0, sV1);
        float qx[4] = float[4](0.0, 0.0, 1.0, 1.0);
        float qy[4] = float[4](yBase, yBase, yBase, yBase);
        float qz[4] = float[4](1.0, 0.0, 0.0, 1.0);
        int lmK[4];
        float aoK[4];
        for (int k = 0; k < 4; k++) {
            int lmt;
            float aot;
            luzNoParalelaFl(gx, gy, gz, 0, qx[k], qy[k], qz[k], usaAO, lmt, aot);
            lmK[k] = lmt;
            aoK[k] = aot;
        }
        emitirQuadFl(lx, ly, lz, qx, qy, qz, qu, qv, lmK, aoK, usaAO, 0,
                tr, tg, tb, material, false, capaB);
    }

    float E = 0.001;
    float E2 = 0.999;
    for (int kd = 0; kd < 4; kd++) {
        int dir;
        float h1;
        float h2;
        float x1;
        float x2;
        float z1;
        float z2;
        if (kd == 0) {
            dir = 2;
            h1 = nw;
            h2 = ne;
            x1 = 0.0;
            x2 = 1.0;
            z1 = E;
            z2 = E;
        } else if (kd == 1) {
            dir = 3;
            h1 = se;
            h2 = sw;
            x1 = 1.0;
            x2 = 0.0;
            z1 = E2;
            z2 = E2;
        } else if (kd == 2) {
            dir = 4;
            h1 = sw;
            h2 = nw;
            x1 = E;
            x2 = E;
            z1 = 1.0;
            z2 = 0.0;
        } else {
            dir = 5;
            h1 = ne;
            h2 = se;
            x1 = E2;
            x2 = E2;
            z1 = 0.0;
            z2 = 1.0;
        }
        if (((mf >> uint(dir)) & 1u) == 0u) {
            continue;
        }
        int sidAdj = sidFl(gx + DIR[dir].x, gy + DIR[dir].y, gz + DIR[dir].z);
        bool esOverlay = tieneOverlay && ((desc[baseFl(sidAdj)] & 32u) == 0u);
        float spU0 = esOverlay ? oU0 : fU0;
        float spU1 = esOverlay ? oU1 : fU1;
        float spV0 = esOverlay ? oV0 : fV0;
        float spV1 = esOverlay ? oV1 : fV1;
        float u0 = spU0 + (spU1 - spU0) * 0.0;
        float u1 = spU0 + (spU1 - spU0) * 0.5;
        float v0 = spV0 + (spV1 - spV0) * ((1.0 - h1) * 0.5);
        float v1 = spV0 + (spV1 - spV0) * ((1.0 - h2) * 0.5);
        float v2 = spV0 + (spV1 - spV0) * 0.5;
        float qu[4] = float[4](u1, u1, u0, u0);
        float qv[4] = float[4](v1, v2, v2, v0);
        float qx[4] = float[4](x2, x2, x1, x1);
        float qy[4] = float[4](h2, yBase, yBase, h1);
        float qz[4] = float[4](z2, z2, z1, z1);
        int lmK[4];
        float aoK[4];
        if (usaAO) {
            caraDatos(gx, gy, gz, dir, true, lmK, aoK);
        } else {
            CW orig = leerCelda(gx, gy, gz);
            ivec3 dirV = DIR[dir];
            CW ady = leerCelda(gx + dirV.x, gy + dirV.y, gz + dirV.z);
            int lmf = (orig.em != 0) ? 0xF000F0 : ady.lm;
            for (int k = 0; k < 4; k++) {
                lmK[k] = lmf;
                aoK[k] = 1.0;
            }
        }
        emitirQuadFl(lx, ly, lz, qx, qy, qz, qu, qv, lmK, aoK, usaAO, dir,
                tr, tg, tb, material, false, capaB);
        if (!esOverlay) {
            emitirQuadFl(lx, ly, lz, qx, qy, qz, qu, qv, lmK, aoK, usaAO, dir,
                    tr, tg, tb, material, true, capaB);
        }
    }
}

void main() {
    uint bIdx = gl_GlobalInvocationID.x;
    if (bIdx >= 4096u) {
        return;
    }
    // [DELTA] TAMIZ GPU-100 (2026-12-28): cada parte solo emite su rango de bloques. (^o^)
    if (bIdx < push.bInicio || bIdx >= push.bFin) {
        return;
    }
    int lx = int(bIdx & 15u);
    int ly = int((bIdx >> 4u) & 15u);
    int lz = int(bIdx >> 8u);
    int gx = lx + 1;
    int gy = ly + 1;
    int gz = lz + 1;

    uint own = inp[celda(gx, gy, gz)];
    int sid = int(own & 0xFFFFFFu);
    uint mapa = desc[sid];
    int vBase = int(mapa & 0xFFFFFFu);
    int vCount = int(mapa >> 24u);
    int base = baseVarianteCero(sid);
    uint h = desc[base];
    bool esCubo = (h & 1u) != 0u;
    bool esPlantilla = (h & (1u << 28u)) != 0u;
    bool esFluido = (h & 4u) != 0u;
    if (!esCubo && !esPlantilla && !esFluido) {
        return; // ni cubo, ni plantilla, ni fluido (aire u otro)
    }
    // Bit 1 de la cabecera = useAO. Si es 0 (p.ej. bloque emisor: lu>0) la CPU usa el camino
    // FLAT (`FlatLightPipeline`): luz = lightmap de la celda exterior (o FULL_BRIGHT si el bloque
    // origen es emisivo) y brillo = shade direccional SIN AO. (o_-)
    bool usaAO = (h & 2u) != 0u;
    if (vCount > 1) {
        uint vIdx = inp[int(push.varianteBase) + int(bIdx)];
        if (int(vIdx) < vCount) {
            base = int(push.descBase) + (vBase + int(vIdx)) * U_EST;
        }
    }
    uint h1 = desc[base + 1u];
    int aoiPropio = int(h1 & 0xFFFu);
    int material = int((h >> 16u) & 3u);
    int wave = int((h >> 12u) & 15u);
    int tintedMask = int((h >> 21u) & 0x3Fu);
    uint propia = mascaraPropia(bIdx);
    // [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): AO del liquido en u[2] bit 20 (el del modelo va
    // en la cabecera bit1). (o_-)
    bool usaAOF = ((desc[base + 2u] >> 20u) & 1u) != 0u;

    uint colorBloque = 0xFFFFFFFFu;
    if ((push.flags & 1u) != 0u) {
        colorBloque = inp[int(push.tintBase) + int(bIdx)];
    }
    float tr = float((colorBloque >> 16u) & 255u) * (1.0 / 255.0);
    float tg = float((colorBloque >> 8u) & 255u) * (1.0 / 255.0);
    float tb = float(colorBloque & 255u) * (1.0 / 255.0);

    if (esPlantilla) {
        emitirPlantillas(gx, gy, gz, lx, ly, lz, base, h, usaAO, material, wave, propia,
                tr, tg, tb);
        if (!esFluido) {
            return;
        }
    }
    if (esFluido) {
        // [DELTA] TAMIZ T7 WATERLOGGED (2026-12-26): plantilla + liquido en el mismo bloque. (o_-)
        emitirFluidos(gx, gy, gz, lx, ly, lz, base, h, usaAOF, material, tr, tg, tb);
        return;
    }
    uint rostro = desc[base + 2u] & 0x3Fu;
    if (rostro == 0u) {
        return;
    }

    for (int d = 0; d < 6; d++) {
        // [DELTA] TAMIZ T7 FORMAS (2026-12-26): cara visible segun la mascara exacta de la CPU. (o_-)
        if (((rostro >> uint(d)) & 1u) == 0u || ((propia >> uint(d)) & 1u) == 0u) {
            continue;
        }
        ivec3 dir = DIR[d];

        int fd = base + CARA_BASE + d * CARA_UNTS;
        uint f0 = desc[fd];
        int tinted = int((f0 >> 14u) & 1u);
        float shade = ((f0 & 8192u) != 0u) ? SHADE[d] : 1.0;

        // --- Luz/AO de la cara: suave (AoFaceData, cara alineada) o FLAT si `usaAO` es 0. (o_-)
        int ox = gx + dir.x;
        int oy = gy + dir.y;
        int oz = gz + dir.z;
        CW e = leerCelda(ox, oy, oz);
        int lmC[4];
        float aoC[4];
        if (usaAO) {
            // [DELTA] TAMIZ T6-B (2026-12-26): una sola implementacion (caraDatos) para cubos,
            // plantillas y fluidos. (o_-)
            caraDatos(gx, gy, gz, d, true, lmC, aoC);
        } else {
            // FlatLightPipeline: si el bloque origen es emisivo -> FULL_BRIGHT; si no, lightmap de
            // la celda exterior. Brillo = shade direccional sin AO (aoC = 1). (o_-)
            CW orig = leerCelda(gx, gy, gz);
            int lmf = (orig.em != 0) ? 0xF000F0 : e.lm;
            lmC[0] = lmf;
            lmC[1] = lmf;
            lmC[2] = lmf;
            lmC[3] = lmf;
            aoC[0] = 1.0;
            aoC[1] = 1.0;
            aoC[2] = 1.0;
            aoC[3] = 1.0;
        }

        uint qc = desc[fd + 5u];
        float qr = float(qc & 255u) * (1.0 / 255.0);
        float qg = float((qc >> 8u) & 255u) * (1.0 / 255.0);
        float qb = float((qc >> 16u) & 255u) * (1.0 / 255.0);
        uint mid = desc[fd + 6u];
        int qmu = int(mid & 1023u);
        int qmv = int((mid >> 10u) & 1023u);

        // 4 vertices: se empaquetan antes de reservar hueco por si hay overflow. (o_-)
        uint verts[16];
        for (int k = 0; k < 4; k++) {
            int esquinaQ = int((f0 >> uint(3 * k)) & 7u);
            int ci = -1;
            for (int i = 0; i < 4; i++) {
                if (ESQ[d][i] == esquinaQ) {
                    ci = i;
                    break;
                }
            }
            if (ci < 0) {
                ci = k;
            }
            int lmK = lmC[ci];
            float br = aoC[ci] * shade;
            float r = qr * br * (tinted != 0 ? tr : 1.0);
            float g = qg * br * (tinted != 0 ? tg : 1.0);
            float b = qb * br * (tinted != 0 ? tb : 1.0);
            int ir = int(r * 255.0) & 255;
            int ig = int(g * 255.0) & 255;
            int ib = int(b * 255.0) & 255;
            int r5 = cuant(float(ir) / 255.0 * 31.0, 31);
            int g6 = cuant(float(ig) / 255.0 * 63.0, 63);
            int b5 = cuant(float(ib) / 255.0 * 31.0, 31);

            int sl = (lmK >> 16) & 255;
            int bl = lmK & 255;
            int light = (sl << 16) | bl;
            light = (light & ~15) | wave;
            // OJO: el nibble de altura sale de `(light >>> 16) & 0xF` = bits bajos de `sl` (=4*suma
            // de cielo, con residuo cuando la media no es entera) y solo se SUSTITUYE cuando hay ola.
            // Ponerlo a cero con wave==0 cambiaba el vertice respecto a la CPU. (x_x)
            int heightNibble = sl & 15;
            if (wave != 0) {
                float localHeight = float((esquinaQ >> 1) & 1);
                float weight = clamp(localHeight, 0.0, 1.0);
                heightNibble = int(floor(weight * 15.0 + 0.5));
                light = (light & ~0xF0000) | (heightNibble << 16);
            }
            int blockL = (light >> 4) & 15;
            int skyL = (light >> 20) & 15;

            int cx = lx + (esquinaQ & 1);
            int cy = ly + ((esquinaQ >> 1) & 1);
            int cz = lz + ((esquinaQ >> 2) & 1);
            uint uvv = desc[fd + 1u + uint(k)];
            int qu = int(uvv & 4095u);
            int qv = int((uvv >> 12u) & 4095u);

            uint w[4] = uint[4](0u, 0u, 0u, 0u);
            pon(w, 0, 12, uint(cx * 128));
            pon(w, 12, 12, uint(cy * 128));
            pon(w, 24, 12, uint(cz * 128));
            pon(w, 36, 4, uint(blockL));
            pon(w, 40, 4, uint(skyL));
            pon(w, 44, 4, uint(wave));
            pon(w, 48, 4, uint(heightNibble));
            pon(w, 52, 5, uint(r5));
            pon(w, 57, 6, uint(g6));
            pon(w, 63, 5, uint(b5));
            pon(w, 68, 12, uint(qu));
            pon(w, 80, 12, uint(qv));
            pon(w, 92, 10, uint(qmu));
            pon(w, 102, 10, uint(qmv));
            pon(w, 112, 2, uint(material));
            verts[k * 4] = w[0];
            verts[k * 4 + 1] = w[1];
            verts[k * 4 + 2] = w[2];
            verts[k * 4 + 3] = w[3];
        }

        escribirQuad(verts, esCapaB(h));
    }
}
