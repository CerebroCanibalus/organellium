#version 450

// [DELTA] S4-decies-octies (2026-11-22) **LA LISTA DE EMISORES DEL BLOOM.**
//
// QUE HACE: recorre el ANILLO de emisores que LUMINA ya tiene en GPU (el mismo buffer que lee el
// far tier: `SectionEmitters.buffer()`), y deja una lista COMPACTA de los que estan cerca de la
// camara. El splat la recorre despues.
//
// POR QUE UNA LISTA Y NO EL ANILLO DIRECTO: el anillo tiene 1024 slots (16x4x16 secciones = +-128
// bloques) y hasta 32 emisores por slot => recorrerlo POR PIXEL serian millones de iteraciones. Con
// la lista, el coste del splat es "pixeles x emisores cercanos" y casi siempre son 0-5. (^o^)
//
// EL ANILLO ES UNA MASCARA: el slot de una seccion de mundo es `((sy&3)*16 + (sz&15))*16 + (sx&15)`
// (espejo de `VoxelOccupancyBuffer.ringSlot` y de `orgRingSlot` del include). O sea que el slot se
// DESPEJA: sx = s & 15, sz = (s >> 4) & 15, sy = (s >> 8) & 3, y la seccion de mundo es
// `origen + eso`. Si esta cuenta no coincide con la del include, el bloom se cuelga de la seccion
// equivocada y el halo sale en otro sitio: es la landmine 175 (un numero en tres sitios). (x_x)
//
// EL EMISOR: `u0` lleva la posicion local (4 bits por eje) y el NIVEL (4 bits); `u1` el COLOR en
// 0x00RRGGBB, el MISMO empaquetado que desempana el far tier (`colMax & 255` = R). (o_-)

layout (local_size_x = 64) in;

// binding 0 = el registro de emisores del anillo (65 uints por slot: 1 + 2*32).
layout (std430, binding = 0) readonly buffer EmitterData {
    uint emitter[];
};

// binding 1 = la lista compacta. [0] = cuantos hay; despues 8 uints por emisor.
layout (std430, binding = 1) buffer ListData {
    uint lista[];
};

layout (push_constant) uniform ListPush {
    int orgSecX;
    int orgSecY;
    int orgSecZ;
    float camX;
    float camY;
    float camZ;
    float alcance;          // en bloques: mas lejos que esto no aporta halo
    uint tope;              // emisores que caben en la lista
} pc;

const uint EMITTER_UINTS = 65u;
const uint MAX_EMITTERS = 32u;
const uint SLOTS = 1024u;
const uint ENTRADA = 8u;

void main() {
    uint s = gl_GlobalInvocationID.x;
    if (s >= SLOTS) {
        return;
    }
    uint count = min(emitter[s * EMITTER_UINTS], MAX_EMITTERS);
    if (count == 0u) {
        return;
    }

    ivec3 org = ivec3(pc.orgSecX, pc.orgSecY, pc.orgSecZ);
    // [DELTA] S4-decies-nonies (2026-11-22) **EL SLOT NO ES UNA POSICION EN LA CAJA.**
    //
    // El anillo es una mascara de la coordenada de MUNDO (`sx & 15`), no del desplazamiento desde
    // el origen. Y el origen NO esta alineado: `ensureAnchor` lo pone en `anchorSx - BOX_X/2`, o
    // sea desplazado 8 secciones. Con el despeje directo, un emisor de la seccion local 0 caia en
    // la seccion 6 de la caja: el halo salia a 96 bloques del emisor. Es la landmine 163 (ya pago
    // esto una vez con el albedo). La forma correcta es compensar el origen:
    //
    //     local = (crudo - (org & mascara)) & mascara
    //
    // Puerta: `BloomCoherenciaTest.elAnilloSeDespejaIgualEnLosTresSitios` hace el round-trip con
    // un origen NO alineado a proposito. (x_x)
    ivec3 mascara = ivec3(15, 3, 15);
    ivec3 crudo = ivec3(int(s & 15u), int((s >> 8u) & 3u), int((s >> 4u) & 15u));
    ivec3 sec = org + ((crudo - (org & mascara)) & mascara);
    vec3 cam = vec3(pc.camX, pc.camY, pc.camZ);

    for (uint e = 0u; e < count; e++) {
        uint u0 = emitter[s * EMITTER_UINTS + 1u + e * 2u];
        uint u1 = emitter[s * EMITTER_UINTS + 2u + e * 2u];
        int level = int((u0 >> 12u) & 15u);
        if (level <= 0) {
            continue;
        }
        // EL CENTRO DEL BLOQUE (+0.5) y no su esquina: con la esquina la proyeccion se va medio
        // bloque y en un halo de 10 px eso es un cuarto del radio. (o_-)
        vec3 p = vec3(sec * 16) + vec3(float(int(u0 & 15u)), float(int((u0 >> 4u) & 15u)),
                                       float(int((u0 >> 8u) & 15u))) + 0.5;
        vec3 rel = p - cam;
        if (dot(rel, rel) > pc.alcance * pc.alcance) {
            continue;
        }

        uint slot = atomicAdd(lista[0], 1u);
        if (slot >= pc.tope) {
            continue;               // la lista esta llena: se descarta (y se DICE en el log)
        }
        uint b = 1u + slot * ENTRADA;
        lista[b + 0u] = floatBitsToUint(rel.x);
        lista[b + 1u] = floatBitsToUint(rel.y);
        lista[b + 2u] = floatBitsToUint(rel.z);
        lista[b + 3u] = u1;
        lista[b + 4u] = uint(level);
    }
}
