#version 450

// [DELTA] (2026-10-29) G3: EL ORDEN DEL TRANSLUCIDO, EN LA GPU. (o_o)
//
// POR QUE EXISTE: el orden de los quads translucidos de una seccion es atras->delante y depende de la
// camara, asi que hoy la CPU reordena hasta 15 secciones por frame (SortTransparencyTask): lee los
// centros, calcula distancias, hace un mergeSort y vuelve a subir el index buffer. Ese trabajo es de
// CPU por frame y por seccion, y ademas tiene TECHO (15). Aqui se hace en la GPU, sin techo y sin
// tocar la CPU.
//
// POR QUE EL KERNEL LEE LOS VERTICES Y NO UN BUFFER DE CENTROS: los centros ya estan en la CPU
// (TranslucentQuadAnalyzer los guarda), pero subirlos seria otro buffer, otra subida por frame y otra
// copia de lo mismo. Las posiciones de los 4 vertices del quad YA estan en VRAM (es el buffer de
// vertices de la seccion). Derivar el centro de ahi es leer 4 shorts: cero memoria nueva, cero
// subidas. (o_o)
//
// POR QUE BITONIC Y NO UN SORT POR CUBOS: el camino de CPU usa un mergeSort ESTABLE (empates: gana el
// indice menor) y la puerta de esta fase es PARIDAD de cristales. Un sort por cubos cambia el orden
// en los empates y en las fronteras de cubo: seria mas barato y no seria el mismo dibujo. Bitonic con
// desempate por indice reproduce el orden de la CPU EXACTAMENTE. (x_x)
//
// ESPACIO DE COORDENADAS (esto costo mirar el codigo, no se deduce): las posiciones de un vertice del
// terreno son LOCAL-AL-SECCION (0..16) codificadas como short = (pos - 4) * 2048, y el shader
// (terrain.vsh) reconstruye posicion de mundo con ChunkOffset + baseOffset. Como la distancia es
// INVARIANTE a traslacion, aqui se trabaja directamente en el sistema RELATIVO A LA CAMARA que usa el
// shader: p = short/2048 + 4 + (origenSeccion - camara). Es la misma cuenta que hace la CPU
// (setupQuadSorting con camara - origen de seccion), asi que el orden coincide POR CONSTRUCCION.
//
// SALIDA: 6 indices por quad (dos triangulos: 0,1,2 y 2,3,0) escritos como 3 uints (el index buffer es
// UINT16 y firstIndex es PAR, garantia que comprueba el lado Java antes de despachar).

layout (local_size_x = 256) in;

layout (std430, binding = 0) readonly buffer VertexData {
    uint vdata[];
};

layout (std430, binding = 1) buffer IndexData {
    uint idata[];
};

// Binding 2: SOLO para verificacion (el flag `flags.y` dice el hueco). El kernel deja aqui el orden
// que acaba de producir para que la CPU lo compare con SU orden sobre los MISMOS datos. Sin esto,
// "el sort corre" y "el sort ordena bien" se ven igual en el log, y ese es el error que ya costo una
// campana en este proyecto. Se escribe solo cuando se verifica: apagado no cuesta ni un store. (x_x)
layout (std430, binding = 2) buffer VerifyData {
    uint vorders[];
};

layout (push_constant) uniform SortData {
    // x = quadCount, y = baseVertex (elementos), z = firstIndex (elementos), w = stride del vertice en UINTS
    vec4 header;
    // x = 1 si el formato es COMPRIMIDO (shorts), 0 si son floats; y = hueco de verificacion;
    // z = bits del POS_OFFSET (+4.0 en comprimido, 0.0 si no) como float crudo
    uvec4 flags;
    // xyz = CAMARA relativa al origen de la seccion (como 'setupQuadSorting' en la CPU); w = escala
    vec4 origin;
};

const uint MAX_QUADS = 1024u;
const uint THREADS = 256u;
const uint UINT_MAX = 0xFFFFFFFFu;

// Clave y valor viajan en DOS arrays: el empaquetado en un u64 seria mas corto pero exige shaderInt64
// (una feature que hoy NO se pide al device), y pedirla se hace por otro motivo, no por un sort. (o_o)
shared uint sKey[MAX_QUADS];
shared uint sVal[MAX_QUADS];

// Mapa float -> uint que RESPETA EL ORDEN de los floats (los negativos se invierten). Es el truco de
// siempre; aqui el detalle que importa: la clave final es el COMPLEMENTO, porque el orden que pide el
// translucido es DESCENDENTE (primero el mas lejano). (^-^)
uint sortableKey(float f) {
    uint u = floatBitsToUint(f);

    if ((u & 0x80000000u) != 0u) {
        return ~u;
    }

    return u | 0x80000000u;
}

// Cuenta de signo de un short leido de la mitad baja (shift = 0) o alta (shift = 16) de un uint. (o_o)
int signedShort(uint word, uint shift) {
    return int(word << (16u - shift)) >> 16;
}

// LA MISMA CUENTA QUE LA CPU, OPERACION POR OPERACION (y por eso coincide bit a bit).
//
// La CPU (TranslucentSortVulkan.captureFromBuffer) decodifica CADA vertice como
//     p = short * (1/2048) + 4.0
// y despues promedia:  centro = (p0 + p1 + p2 + p3) * 0.25.
// Mi primera version sumaba los shorts crudos y aplicaba la escala al final. Es equivalente en real,
// NO en coma flotante: medido, 5 de 6 secciones coincidian y una (104 quads casi equidistantes) salia
// con otro orden por un ulp. Se replica el orden exacto y se acaba la discusion. (x_x)
vec3 quadCenter(uint quad) {
    uint baseVertex = uint(header.y);
    uint stride = uint(header.w);
    float posOffset = uintBitsToFloat(flags.z);

    vec3 sum = vec3(0.0);

    for (uint v = 0u; v < 4u; ++v) {
        uint wordBase = (baseVertex + quad * 4u + v) * stride;
        vec3 p;

        if (flags.x == 2u) {
            // [DELTA] TAMIZ T3 VERTICE16 (2026-12-25): posicion 12 bits c/u (1/128 de bloque).
            // Misma cuenta que `TranslucentSortVulkan.captureFromBuffer` (v16) y `Vertice16`. (o_-)
            uint w0 = vdata[wordBase];
            uint w1 = vdata[wordBase + 1u];
            float qx = float(w0 & 0xFFFu);
            float qy = float((w0 >> 12u) & 0xFFFu);
            float qz = float(((w0 >> 24u) & 0xFFu) | ((w1 & 0xFu) << 8u));

            p = vec3(qx, qy, qz) * origin.w + posOffset;
        } else if (flags.x != 0u) {
            // Comprimido: 3 shorts a partir del primer uint (x e y en el uint 0, z en el 1). (o_o)
            uint w0 = vdata[wordBase];
            uint w1 = vdata[wordBase + 1u];

            p = vec3(float(signedShort(w0, 0u)), float(signedShort(w0, 16u)), float(signedShort(w1, 0u)))
                    * origin.w + posOffset;
        } else {
            // Sin comprimir: 3 floats (ya son posicion, sin offset). (o_o)
            p = vec3(uintBitsToFloat(vdata[wordBase]),
                     uintBitsToFloat(vdata[wordBase + 1u]),
                     uintBitsToFloat(vdata[wordBase + 2u]));
        }

        sum += p;
    }

    return sum * 0.25;
}

// Devuelve true si (ka,va) va DESPUES de (kb,vb) en el orden final: clave mayor, y en empate el indice
// mayor. El desempate es lo que hace que esto sea identico a un sort ESTABLE como el de la CPU. (o_o)
bool after(uint ka, uint va, uint kb, uint vb) {
    return ka > kb || (ka == kb && va > vb);
}

void main() {
    uint tid = gl_LocalInvocationID.x;
    uint quadCount = uint(header.x);

    for (uint i = tid; i < MAX_QUADS; i += THREADS) {
        if (i < quadCount) {
            // La distancia se toma a la camara RELATIVA A LA SECCION, igual que 'setupQuadSorting'
            // en la CPU. El cuadrado se escribe termino a termino (no dot) para no dejar que el
            // compilador lo funda en FMA con otro redondeo. (x_x)
            vec3 d = quadCenter(i) - origin.xyz;
            float distSq = d.x * d.x + d.y * d.y + d.z * d.z;

            sKey[i] = ~sortableKey(distSq);
            sVal[i] = i;
        } else {
            // Los huecos de relleno caen al FINAL: clave maxima y valor maximo. (o_o)
            sKey[i] = UINT_MAX;
            sVal[i] = UINT_MAX;
        }
    }

    barrier();

    // Bitonic ascendente sobre MAX_QUADS (potencia de dos, por eso el relleno). (^o^)
    for (uint k = 2u; k <= MAX_QUADS; k <<= 1u) {
        for (uint j = k >> 1u; j > 0u; j >>= 1u) {
            for (uint i = tid; i < MAX_QUADS; i += THREADS) {
                uint partner = i ^ j;

                if (partner > i) {
                    bool ascending = (i & k) == 0u;

                    uint ka = sKey[i];
                    uint va = sVal[i];
                    uint kb = sKey[partner];
                    uint vb = sVal[partner];

                    bool swap = ascending ? after(ka, va, kb, vb) : after(kb, vb, ka, va);

                    if (swap) {
                        sKey[i] = kb;
                        sVal[i] = vb;
                        sKey[partner] = ka;
                        sVal[partner] = va;
                    }
                }
            }

            barrier();
        }
    }

    // Escritura: 6 indices por quad como 3 uints, en el MISMO orden que ChunkBufferSorter.writeOrder
    // ({4q, 4q+1, 4q+2, 4q+2, 4q+3, 4q}). Medio uint por indice => firstIndex tiene que ser par. (x_x)
    uint firstIndex = uint(header.z);

    for (uint i = tid; i < quadCount; i += THREADS) {
        uint quad = sVal[i];
        // `out` es palabra RESERVADA en GLSL: usarla como nombre es un error de sintaxis que solo se
        // ve al compilar el shader (aqui: "unexpected OUT"), no al escribir. (x_x)
        uint dst = (firstIndex + i * 6u) >> 1u;
        uint bv = quad * 4u;

        idata[dst] = bv | ((bv + 1u) << 16);
        idata[dst + 1u] = (bv + 2u) | ((bv + 2u) << 16);
        idata[dst + 2u] = (bv + 3u) | (bv << 16);
    }

    // Verificacion: se deja el orden ENTERO (con el relleno incluido) para que la comparacion de la
    // CPU sea total y no solo de los primeros quads. (o_o)
    if (flags.y != 0u) {
        // Dos mitades por hueco: el ORDEN y la CLAVE que lo justifica. Con la clave, la CPU puede
        // distinguir "ordeno distinto" de "leyo otros vertices", que son dos bugs distintos. (o_o)
        uint base = (flags.y - 1u) * MAX_QUADS * 2u;

        for (uint i = tid; i < MAX_QUADS; i += THREADS) {
            vorders[base + i] = sVal[i];
            vorders[base + MAX_QUADS + i] = sKey[i];
        }
    }
}
