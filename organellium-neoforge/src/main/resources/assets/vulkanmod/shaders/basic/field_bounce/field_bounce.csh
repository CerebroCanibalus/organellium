#version 450

// [DELTA] P7.4 (2026-10-20): EL REBOTE (la luz que dobla una esquina, y llega con color).
//
// QUE ES: la segunda mitad del far tier. El gather (`field_far.csh`) calcula la luz DIRECTA de cada
// celda (la ley unica: la de vanilla y su cola). Este compute calcula la luz que LLEGA a cada celda
// DESDE SUS VECINAS (la que ya reboto) => la que dobla una esquina, atraviesa un pasillo o tiÃ±e una
// pared del color de la fuente que esta al otro lado.
//
// POR QUE UN PING-PONG (dos imagenes): el rebote de este frame necesita el rebote del frame ANTERIOR
// (de ahi salen los rebotes de 2, 3 y 4 saltos, gratis: cada frame se acumula un salto mas). Leer y
// escribir la misma imagen en un dispatch es una carrera => dos imagenes y se intercambian.
//
// POR QUE LA VISIBILIDAD ES LO IMPORTANTE: el rebote no se propaga por la geometria, sino POR LA
// VISIBILIDAD (el mismo march `occluded` que usan el near tier y el gather => una sola verdad en todo
// el sistema). Una celda detrÃ¡s de un muro no recibe nada; una celda alrededor de una esquina recibe
// lo que pasa por la abertura => ESO es "doblar la esquina".
//
// LA ATENUACION POR SALTO: el peso `pc.weight` se aplica POR VECINO. Con 26 vecinos, el total por
// salto es 26*weight => tiene que ser < 1 para que el rebote CONVERJA (si no, la luz se acumula sin
// limite y aparece el "velo gris" que se vio antes: el difusion del paper con el factor mal
// normalizado). Con weight=0.01 el total es 0.26 => el estado estacionario del rebote es ~0.35 del
// direct (visible, sin velo) y los saltos siguientes se multiplican por 0.26 (=> 3-4 saltos relays).
//
// LA COLOR: la celda fuente aporta su RGB => la luz que llega conserva el color => la luz que dobla
// una esquina ROJA sigue siendo roja. Eso es lo que el General pidio ("luz de color").

layout(local_size_x = 64) in;

// La luz DIRECTA por celda (la del gather).
layout(binding = 0, rgba8) readonly uniform image2D farDirect;
// El rebote del frame anterior (el ping-pong).
layout(binding = 1, rgba8) readonly uniform image2D farBouncePrev;
// El rebote de este frame.
layout(binding = 2, rgba8) writeonly uniform image2D farBounce;
// La grilla de ocupacion (para la visibilidad).
layout(std430, binding = 3) readonly buffer OccupancyData {
    uint words[];
};

layout(push_constant) uniform BouncePush {
    uint orgSecX;
    uint orgSecY;
    uint orgSecZ;
    float weight;      // la atenuacion por salto y por vecino
    uint pad0;
    uint pad1;
    uint pad2;
} pc;

// La celda gruesa, el anillo y el atlas (compartidos con el gather y el composito).
#include "organellium_far.glsl"
// La oclusion (el march) y el anillo de las SECCIONES (compartidos con el horneado).
#include "organellium_occlusion.glsl"

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= FAR_CELLS) {
        return;
    }
    ivec3 cellPos = farCellOf(id);
    ivec3 orgSec = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    ivec3 orgCell = orgSec * 2;                    // la caja en celdas (2 celdas por seccion)
    ivec3 worldCell = orgCell + cellPos;
    ivec3 center = worldCell * 8 + 4;              // el centro de la celda (en bloques de mundo)

    vec3 sum = vec3(0.0);
    for (int dy = -1; dy <= 1; dy++) {
        for (int dz = -1; dz <= 1; dz++) {
            for (int dx = -1; dx <= 1; dx++) {
                if (dx == 0 && dy == 0 && dz == 0) {
                    continue;                       // no es una vecina de si misma
                }
                ivec3 nc = cellPos + ivec3(dx, dy, dz);
                if (nc.x < 0 || nc.x >= FAR_CELL_X || nc.y < 0 || nc.y >= FAR_CELL_Y
                        || nc.z < 0 || nc.z >= FAR_CELL_Z) {
                    continue;                       // fuera de la caja: no hay dato
                }
                int nslot = farRingSlot(orgCell + nc);
                // Lo que la celda vecina tiene: su directa MAS su rebote (asi el rebote se acumula
                // un salto por frame, y el 2Âº, 3Âº y 4Âº salto salen gratis).
                //
                // [DELTA] P8 (2026-10-21): LA SEMILLA DIRECTA SE MULTIPLICA POR EL ALFA.
                // EL ALFA DEL GATHER = la marca de autoridad del near tier (1 = el near tier calla
                // aqui, o sea que esta celda solo tiene la COLA del far tier; 0 = el near tier
                // manda en esta celda, o sea que su luz DIRECTA ya la tiene el near tier, con su
                // oclusion por bloque). Sin esto, el rebote repartia la luz DIRECTA de un emisor
                // como si fuera luz lejana => la luz se colaba por los muros y "todo" se veía plano
                // (y como el rebote se autoalimenta frame a frame, se extendia a 8 bloques por
                // frame). Con esto, el rebote transporta SOLO la cola (la luz que el near tier no
                // cubre) => la GI de verdad (la que dobla una esquina) sin romper los muros.
                vec4 nDirect = imageLoad(farDirect, farTexel(nslot));
                vec3 src = nDirect.rgb * nDirect.a
                        + imageLoad(farBouncePrev, farTexel(nslot)).rgb;
                if (max(src.r, max(src.g, src.b)) <= 0.0) {
                    continue;                       // la vecina no tiene luz: no hay nada que traer
                }
                ivec3 ncenter = (orgCell + nc) * 8 + 4;
                // LA VISIBILIDAD (el march del near tier): la luz no pasa por los muros => la que dobla
                // una esquina pasa por la abertura.
                if (occluded(ncenter, center, orgSec, pc.pad0 != 0u)) {
                    continue;
                }
                sum += src;
            }
        }
    }
    vec3 outv = sum * pc.weight;
    imageStore(farBounce, farTexel(farRingSlot(worldCell)), vec4(outv, 1.0));
}
