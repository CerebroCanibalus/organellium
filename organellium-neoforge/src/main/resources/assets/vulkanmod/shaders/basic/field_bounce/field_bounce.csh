#version 450

// [DELTA] P7.4 (2026-10-20): EL REBOTE (la luz que dobla una esquina, y llega con color).
//
// QUE ES: la segunda mitad del far tier. El gather (`field_far.csh`) calcula la luz DIRECTA de cada
// celda (la ley unica: la de vanilla y su cola). Este compute calcula la luz que LLEGA a cada celda
// DESDE SUS VECINAS (la que ya reboto) => la que dobla una esquina, atraviesa un pasillo o tine una
// pared del color de la fuente que esta al otro lado.
//
// POR QUE UN PING-PONG (dos imagenes): el rebote de este frame necesita el rebote del frame ANTERIOR
// (de ahi salen los rebotes de 2, 3 y 4 saltos, gratis: cada frame se acumula un salto mas). Leer y
// escribir la misma imagen en un dispatch es una carrera => dos imagenes y se intercambian.
//
// ============================================================================================
// [DELTA] (2026-11-14) LA APERTURA POR CARA: 6 LECTURAS, NO 26 MARCHES.
//
// LO QUE HABIA: por cada una de las 26 vecinas de cada celda, un march de visibilidad
// (`occluded`) de hasta 8-14 pasos, con hasta 4 lecturas de la grilla por paso. En numeros:
// 2048 celdas x 26 vecinas = **53.000 marches POR FRAME** (~1,5 millones de lecturas del buffer
// de la grilla) para decidir algo que solo cambia cuando cambia la GEOMETRIA, no la luz. Era el
// gasto mas grande de LUMINA y el que menos aportaba: el rebote es un transporte difuso, no un
// trazado de rayos.
//
// LO QUE HAY AHORA: la **apertura de cada una de las 6 caras** de la celda, medida con 4 muestras
// de la grilla en el plano que separa las dos celdas (24 lecturas por celda y frame = **49.000
// lecturas**, treinta veces menos que antes). Es la apertura por cara del paper ("Dynamic
// Voxel-Based GI"): la luz pasa por la parte de la cara que no esta tapada, y las diagonales salen
// del ENCADENAMIENTO de caras (un salto mas, gratis: es un ping-pong temporal).
//
// EL TECHO DEL REBOTE CAMBIA, Y ESO SE PAGA EN EL PESO: con 26 vecinas el total por salto era
// 26*weight = 0,26; con 6 caras hay que subir `weight` para conservar el mismo estado estacionario
// (0,043*6 = 0,258). El default vive en `OrganelliumFarField.BOUNCE_WEIGHT` y esta documentado alli.
// Si el jugador ve el rebote flojo o pasado, esa es la perilla (y con 6 caras es mucho mas barato
// subirla que antes).
//
// LO QUE SE PIERDE (declarado): una celda diagonalmente detras de una esquina ya no recibe en UN
// salto, recibe en dos; el ping-pong lo paga con un frame de retardo, y el retardo del far tier ya
// estaba aceptado. Y la apertura es BINARIA por muestra (4 muestras de 1 bloque en una cara de 8x8):
// una rendija de 1 bloque en una cara de 8 se pierde 1 de cada 4 veces. Con 4 muestras la apertura
// es un multiplo de 1/4, que a 8 bloques de celda es lo que el ojo puede resolver.
// ============================================================================================

layout(local_size_x = 64) in;

// La luz DIRECTA por celda (la del gather).
layout(binding = 0, rgba8) readonly uniform image2D farDirect;
// El rebote del frame anterior (el ping-pong).
layout(binding = 1, rgba8) readonly uniform image2D farBouncePrev;
// El rebote de este frame.
layout(binding = 2, rgba8) writeonly uniform image2D farBounce;
// La grilla de ocupacion (la apertura de las caras).
layout(std430, binding = 3) readonly buffer OccupancyData {
    uint words[];
};

layout(push_constant) uniform BouncePush {
    uint orgSecX;
    uint orgSecY;
    uint orgSecZ;
    float weight;      // la atenuacion por salto y por cara
    uint pad0;
    uint pad1;
    uint pad2;
} pc;

// La celda gruesa, el anillo y el atlas (compartidos con el gather y el composito).
#include "organellium_far.glsl"
// La oclusion: aqui solo se usa `opacidadRel` (la apertura), NO el march. El include sigue siendo el
// unico dueno de la grilla (espejo de `VoxelOccupancyBuffer.opacidadRel`).
#include "organellium_occlusion.glsl"

/**
 * [DELTA] (2026-11-14) LA APERTURA DE UNA CARA, EN 0..4 (cuartos).
 *
 * <p>Se muestrean 4 bloques del PLANO que separa las dos celdas (el mismo plano para las dos, asi
 * que la apertura es SIMETRICA por construccion: A hacia B y B hacia A dan el mismo numero). Un
 * bloque CUBO LLENO (opacidad 3) tapa su cuarto; una losa o una capa de nieve NO (dejan pasar la
 * luz atenuada, y el rebote no la corta: la atenuacion ya la aplica el gather).</p>
 *
 * @param plano   la coordenada del bloque del plano de la cara (el borde de la celda)
 * @param eje     el eje normal de la cara (0 = X, 1 = Y, 2 = Z)
 * @param orgSec  el origen de la caja (en secciones) para `opacidadRel`
 */
int aperturaCara(ivec3 plano, int eje, ivec3 orgSec) {
    // Los 4 puntos de muestreo: a 1/4 y 3/4 del lado de la celda (8 bloques) en los otros dos ejes.
    int a = 2;
    int b = 5;
    int abiertos = 0;
    for (int i = 0; i < 4; i++) {
        int u = (i == 0 || i == 2) ? a : b;
        int v = (i < 2) ? a : b;
        ivec3 p = plano;
        if (eje == 0) {
            p.y += u;
            p.z += v;
        } else if (eje == 1) {
            p.x += u;
            p.z += v;
        } else {
            p.x += u;
            p.y += v;
        }
        if (opacidadRel(p, orgSec) < 3) {
            abiertos++;      // no es un cubo lleno: la luz pasa (atenuada, pero pasa)
        }
    }
    return abiertos;
}

void main() {
    int id = int(gl_GlobalInvocationID.x);
    if (id >= FAR_CELLS) {
        return;
    }
    ivec3 cellPos = farCellOf(id);
    ivec3 orgSec = ivec3(int(pc.orgSecX), int(pc.orgSecY), int(pc.orgSecZ));
    ivec3 orgCell = orgSec * 2;                    // la caja en celdas (2 celdas por seccion)
    ivec3 worldCell = orgCell + cellPos;
    ivec3 minBlk = worldCell * 8;                  // la esquina de la celda, en bloques de mundo

    vec3 sum = vec3(0.0);
    // [DELTA] (2026-11-14) LAS SEIS CARAS (el eje y el signo), sin diagonales: las diagonales salen
    // del ENCADENAMIENTO entre frames (ping-pong), que es lo que ya hacia el rebote de 2, 3 y 4 saltos.
    for (int eje = 0; eje < 3; eje++) {
        for (int signo = 0; signo < 2; signo++) {
            int d = signo == 0 ? 1 : -1;
            ivec3 nc = cellPos;
            nc[eje] += d;
            if (nc.x < 0 || nc.x >= FAR_CELL_X || nc.y < 0 || nc.y >= FAR_CELL_Y
                    || nc.z < 0 || nc.z >= FAR_CELL_Z) {
                continue;                       // fuera de la caja: no hay dato
            }
            int nslot = farRingSlot(orgCell + nc);
            // Lo que la celda vecina tiene: su directa MAS su rebote (asi el rebote se acumula un
            // salto por frame, y el 2o, 3o y 4o salto salen gratis).
            //
            // [DELTA] P8 (2026-10-21): LA SEMILLA DIRECTA SE MULTIPLICA POR EL ALFA.
            // EL ALFA DEL GATHER = la marca de autoridad del near tier (1 = el near tier calla
            // aqui, o sea que esta celda solo tiene la COLA del far tier; 0 = el near tier manda en
            // esta celda, o sea que su luz DIRECTA ya la tiene el near tier, con su oclusion por
            // bloque). Sin esto, el rebote repartia la luz DIRECTA de un emisor como si fuera luz
            // lejana => la luz se colaba por los muros y "todo" se veia plano.
            vec4 nDirect = imageLoad(farDirect, farTexel(nslot));
            vec3 src = nDirect.rgb * nDirect.a
                    + imageLoad(farBouncePrev, farTexel(nslot)).rgb;
            if (max(src.r, max(src.g, src.b)) <= 0.0) {
                continue;                       // la vecina no tiene luz: no hay nada que traer
            }
            // [DELTA] (2026-11-14) LA APERTURA: 6 caras x 4 muestras = 24 lecturas, en vez del march.
            // El plano de la cara es el BORDE de esta celda en ese eje (el mismo para la vecina).
            ivec3 plano = minBlk;
            if (d > 0) {
                plano[eje] += 8;
            }
            int abiertos = aperturaCara(plano, eje, orgSec);
            if (abiertos == 0) {
                continue;                       // la cara esta tapada: la luz no pasa (el muro tapa)
            }
            sum += src * (float(abiertos) * 0.25);
        }
    }
    imageStore(farBounce, farTexel(farRingSlot(worldCell)), vec4(sum * pc.weight, 1.0));
}