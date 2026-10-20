#version 450

// [DELTA] P5 (2026-10-20): EL FAR TIER REESCRITO COMO "GATHER" (el algoritmo del paper
// "Clustered voxel real-time global illumination", Ayerbe & Patow, CAG 2022).
//
// QUE CAMBIA RESPECTO A LA VERSION ANTERIOR (que era una DIFUSION sobre un grafo de celdas):
//
// 1. NO HAY ITERACION. La version anterior sumaba los 6 vecinos de la celda multiplicados por
//    att=0.94 => el factor por paso era 6*0.94 = 5,6 (>> 1) => LA ITERACION DIVERGIA => en pocos
//    frames todo el volumen se saturaba a 1 => el "transportado" valia ~0,45 en todas partes => el
//    VELO GRIS que seguia al jugador y las cuevas sin oscuridad. El paper NO itera: hace un GATHER.
//
// 2. NO HAY FUENTE NI APERTURA. El paper no usa "la fraccion abierta de la cara": usa la
//    VISIBILIDAD (una linea de Bresenham 3D entre el emisor y el destino). Aqui se usa el MISMO
//    march de oclusion del near tier (`occluded` del include compartido) => la luz no atraviesa
//    las paredes Y LA VISION ES LA MISMA QUE LA DEL NEAR TIER (una sola verdad).
//
// 3. EL FORM FACTOR ES FISICO (el del paper): cos1*cos2/(pi*d^2). Aqui se usa la cola 1/d^2
//    normalizada, multiplicada por el nivel del emisor (su radiancia) y por el `gain` (el knob que
//    decide cuanta luz transportada se ve; el paper lo tiene en unidades radiometricas).
//
// 4. NO LEE EL ATLAS DEL NEAR TIER. La version anterior si lo leia => heredaba los "tiles viejos"
//    del anillo (la causa de las fugas y de las luces incompletas). El gather usa SOLO los emisores
//    y la geometria => es INDEPENDIENTE del near tier => esa familia de bugs desaparece.
//
// 5. NO HAY MASCARA. No hay "tiles validos" que consultar: el gather no depende de que el near tier
//    haya horneado nada.
//
// EL ALCANCE: las celdas son de 8 bloques (16x8x16 = 128x64x128 bloques, la misma caja del near
// tier) y cada celda gathers los emisores de las 27 secciones vecinas (las que estan a +-2
// secciones = +-32 bloques). La luz que se recoge a mas de 15 bloques es la que el near tier NO
// cubre (su radio es el del emisor) => no hay doble cuenta.

layout (local_size_x = 64) in;

// La salida: el color y la intensidad de la luz transportada de cada celda.
layout (binding = 0, rgba8) writeonly uniform image2D farGather;
// La grilla de ocupacion (para la visibilidad).
layout (std430, binding = 1) readonly buffer OccupancyData {
    uint words[];
};
// La lista de emisores por seccion (posicion + nivel + color).
layout (std430, binding = 2) readonly buffer EmitterData {
    uint emitter[];
};

// La caja (en secciones de mundo) + la escala del form factor + el alcance maximo (en bloques).
layout (push_constant) uniform FarPush {
    uint orgSecX;
    uint orgSecY;
    uint orgSecZ;
    float gain;      // la escala del form factor (el knob de "cuanta luz transportada se ve")
    uint reach;      // el alcance maximo en bloques
    uint nearReach;  // el radio del near tier (a partir de aqui el gather actua)
    uint pad0;
} pc;

// La celda gruesa, el anillo y el atlas (compartidos con el composito).
#include "organellium_far.glsl"
// La oclusion (el march) y el anillo de las SECCIONES (compartidos con el horneado).
#include "organellium_occlusion.glsl"

// [DELTA] P5: EL TOPE DE EMISORES POR SECCION. Tiene que ser IGUAL que en Java
// (SectionEmitters.MAX_PER_SECTION = 32) y que en el horneado (field_bake.csh): 1 (count) + 2x32.
const uint EMITTER_UINTS = 65u;
const uint MAX_EMITTERS = 32u;

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= FAR_CELLS) {
        return;
    }
    ivec3 cellPos = farCellOf(id);
    ivec3 orgSec = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    ivec3 orgCell = orgSec * 2;                    // la caja en celdas (2 celdas por seccion)
    ivec3 worldCell = orgCell + cellPos;
    int slot = farRingSlot(worldCell);
    ivec2 texel = farTexel(slot);

    // El CENTRO de la celda (en bloques de mundo): es el punto donde se evalua la luz que llega.
    ivec3 center = worldCell * 8 + 4;

    vec3 sum = vec3(0.0);          // el color acumulado (ponderado)
    float wsum = 0.0;              // la suma de los pesos (la intensidad)
    float reach = float(pc.reach);
    float nearReach = float(pc.nearReach);
    // La seccion del centro: el rango de secciones que se mira (las 27 vecinas).
    ivec3 csec = ivec3(orgSectionOf(center.x), orgSectionOf(center.y), orgSectionOf(center.z));

    for (int dy = -2; dy <= 2; dy++) {
        for (int dz = -2; dz <= 2; dz++) {
            for (int dx = -2; dx <= 2; dx++) {
                ivec3 sec = csec + ivec3(dx, dy, dz);
                ivec3 rel = sec - orgSec;
                if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
                        || rel.z < 0 || rel.z >= BOX_Z) {
                    continue;               // fuera de la caja: no hay dato
                }
                int eslot = orgRingSlot(sec);
                uint count = min(emitter[eslot * EMITTER_UINTS], MAX_EMITTERS);
                for (uint e = 0u; e < count; e++) {
                    uint u0 = emitter[eslot * EMITTER_UINTS + 1u + e * 2u];
                    uint u1 = emitter[eslot * EMITTER_UINTS + 2u + e * 2u];
                    ivec3 ep = sec * 16 + ivec3(int(u0 & 15u), int((u0 >> 4) & 15u),
                            int((u0 >> 8) & 15u));
                    int level = int((u0 >> 12) & 15u);
                    if (level <= 0) {
                        continue;
                    }
                    float d = length(vec3(center - ep));
                    // [DELTA] P5: EL NEAR TIER CUBRE HASTA nearReach (su radio es el del emisor) =>
                    // lo que esta mas lejos NO lo tiene nadie => el gather lo recoge. Asi no hay
                    // doble cuenta (el near tier no aporta nada ahi).
                    if (d <= nearReach || d > reach) {
                        continue;
                    }
                    // El FORM FACTOR (el del paper: 1/d^2) con la radiancia del emisor.
                    float w = pc.gain * (float(level) / 15.0) / (d * d);
                    // La VISIBILIDAD: el MISMO march que el near tier => la luz no atraviesa las
                    // paredes y la vision es una sola verdad en todo el sistema.
                    if (occluded(ep, center, orgSec)) {
                        continue;
                    }
                    sum += vec3(float(u1 & 255u), float((u1 >> 8) & 255u),
                            float((u1 >> 16) & 255u)) * (w / 255.0);
                    wsum += w;
                }
            }
        }
    }

    // La INTENSIDAD es la suma (la luz que llega de verdad) y el COLOR es el promedio ponderado.
    // [DELTA] P5-fix (2026-10-20): LA SUMA SE TOPA. En un campo de lava hay cientos de emisores
    // dentro del alcance => la suma se saturaba a 1 => el gather pintaba el color del emisor (rojo)
    // a plena intensidad por toda la zona => "el velo rojo" que reporto el General. El tope es
    // pequeno: la luz transportada es un Relleno de las sombras, no un foco.
    float inten = min(wsum, 0.30);
    vec3 col = (wsum > 1.0e-5) ? (sum / wsum) : vec3(0.0);
    imageStore(farGather, texel, vec4(col * inten, 1.0));
}
