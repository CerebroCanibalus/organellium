#version 450

// [DELTA] (2026-10-29) F4-B: LA TABLA ES LA FUENTE. (o_o)
//
// POR QUE EXISTE: en F4-A la CPU seguia recorriendo la cola y escribiendo un comando por seccion
// visible, y la GPU solo comprobaba el frustum. Aqui la CPU desaparece del camino: este kernel LEE
// el registro de la tabla (que ya es un VkDrawIndexedIndirectCommand en sus primeros 20 bytes),
// deriva la caja del PROPIO slot (un cubo de 16^3 en el origen del area) y escribe el comando en la
// lista de salida con un contador atomico. El draw lee ese contador como numero de comandos.
//
// POR QUE EL AABB SALE DEL SLOT Y NO DE UN BUFFER DE CAJAS: las secciones del terreno son cubos de
// 16 bloques en una retícula regular. Guardar 32 B por seccion para decir algo que ya dice su indice
// es pagar memoria y ancho de banda por nada, y encima obliga a la CPU a rellenarlo cada frame —
// justo el trabajo que se quiere quitar. Un cubo de 16^3 es CONSERVADOR: la geometria nunca sale de
// su seccion, asi que esto no puede tirar nada visible. (o_o)
//
// ORDEN: la lista de salida queda en orden de SLOT, no en orden de distancia. Da igual para SOLID y
// CUTOUT (opacos: se dibujan con z-buffer). NO da igual para TRANSLUCENT, que necesita atras->delante
// y hoy lo ordena la cola de CPU: ese tipo no pasa por este kernel hasta que exista el sort en GPU.

layout (local_size_x = 64) in;

layout (std430, binding = 0) readonly buffer TableData {
    uint records[];
};

layout (std430, binding = 1) buffer OutCommandData {
    uint outCmds[];
};

layout (std430, binding = 2) buffer CountData {
    uint counts[];
};

layout (push_constant) uniform CullData {
    mat4 viewProj;   // 0..64
    vec4 originRel;  // 64..80: xyz = origen del area RELATIVO A LA CAMARA (bloques); w = slotCount
    uvec4 bases;     // 80..96: x = tipos, y = base de salida (en uints), z = indice del contador, w = tipo
};

const uint RECORD_UINTS = 8u;   // 32 B por registro
const uint CMD_UINTS = 5u;      // 20 B por comando
const uint FLAG_HAS_GEOMETRY = 1u;
const float INFLATE = 1.0;      // margen en bloques: el borde del frustum no decide el dibujo. (o_o)

// Mismo test que lod_cull.csh (Gribb-Hartmann sobre las filas). Se copia a proposito: tener DOS
// versiones distintas de esta cuenta fue lo que hizo imposible comparar sus numeros. (x_x)
bool frustumVisible(vec3 mn, vec3 mx) {
    vec4 r0 = vec4(viewProj[0][0], viewProj[1][0], viewProj[2][0], viewProj[3][0]);
    vec4 r1 = vec4(viewProj[0][1], viewProj[1][1], viewProj[2][1], viewProj[3][1]);
    vec4 r2 = vec4(viewProj[0][2], viewProj[1][2], viewProj[2][2], viewProj[3][2]);
    vec4 r3 = vec4(viewProj[0][3], viewProj[1][3], viewProj[2][3], viewProj[3][3]);

    vec4 planes[6] = vec4[](r3 + r0, r3 - r0, r3 + r1, r3 - r1, r2, r3 - r2);

    for (int i = 0; i < 6; ++i) {
        vec4 plane = planes[i];
        vec3 support = mix(mn, mx, greaterThan(plane.xyz, vec3(0.0)));

        if (dot(plane.xyz, support) + plane.w < 0.0) {
            return false;
        }
    }

    return true;
}

void main() {
    uint slot = gl_GlobalInvocationID.x;

    if (slot >= uint(originRel.w)) {
        return;
    }

    // Registro: (slot * tipos + tipo) * 8 uints. El mismo indexado que SectionTable.addressOf. (x_x)
    uint recBase = (slot * bases.x + bases.w) * RECORD_UINTS;
    uint indexCount = records[recBase];

    if (indexCount == 0u) {
        return;
    }

    if ((records[recBase + 5u] & FLAG_HAS_GEOMETRY) == 0u) {
        return;
    }

    // El slot PACKA la posicion relativa: relX | (relZ << 3) | (relY << 6). (o_o)
    uint relX = slot & 7u;
    uint relZ = (slot >> 3u) & 7u;
    uint relY = slot >> 6u;

    vec3 mn = originRel.xyz + vec3(float(relX) * 16.0, float(relY) * 16.0, float(relZ) * 16.0) - INFLATE;
    vec3 mx = mn + 16.0 + 2.0 * INFLATE;

    if (!frustumVisible(mn, mx)) {
        return;
    }

    uint dst = atomicAdd(counts[bases.z], 1u);
    uint outBase = bases.y + dst * CMD_UINTS;

    outCmds[outBase] = records[recBase];
    outCmds[outBase + 1u] = records[recBase + 1u];
    outCmds[outBase + 2u] = records[recBase + 2u];
    outCmds[outBase + 3u] = records[recBase + 3u];
    outCmds[outBase + 4u] = records[recBase + 4u];
}
