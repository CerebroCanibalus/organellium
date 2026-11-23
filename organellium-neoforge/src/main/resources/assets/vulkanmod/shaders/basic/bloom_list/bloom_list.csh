#version 450

// [DELTA] S4-decies-octies (2026-11-22) **LA LISTA DE EMISORES DEL BLOOM.**
//
// QUE HACE: recorre el ANILLO de emisores que LUMINA ya tiene en GPU (el mismo buffer que lee el
// far tier: `SectionEmitters.buffer()`), y deja una lista COMPACTA de los que estan cerca de la
// camara y SE VEN. El splat la recorre despues.
//
// POR QUE UNA LISTA Y NO EL ANILLO DIRECTO: el anillo tiene 1024 slots (16x4x16 secciones = +-128
// bloques) y hasta 32 emisores por slot => recorrerlo POR PIXEL serian millones de iteraciones. Con
// la lista, el coste del splat es "pixeles x emisores cercanos" y casi siempre son 0-5. (^o^)
//
// LA OCLUSION VA AQUI, NO EN EL SPLAT: una linea de vista por EMISOR (<=256 rayos de <=96 pasos =
// 24k muestras de la rejilla) en vez de una por PIXEL. Y es la misma rejilla y la misma funcion que
// usa el campo (`orgTransmitencia255` del include): una sola verdad de oclusion en todo el sistema.
// Un emisor tapado del todo NO entra en la lista; uno tapado a medias entra con su transmitancia y
// el halo sale mas flojo. (o_-)
//
// EL ANILLO ES UNA MASCARA: el slot de una seccion de mundo es
// `((sy&3)*16 + (sz&15))*16 + (sx&15)` (espejo de `orgRingSlot` del include). Y ojo con el despeje:
// el slot es una mascara de la coordenada de MUNDO, no del desplazamiento desde el origen, y
// `ensureAnchor` deja el origen desplazado BOX/2 => hay que COMPENSAR (`local = (crudo - (org &
// mascara)) & mascara`) o el halo se cuelga de otra seccion (landmine 163). (x_x)
//
// EL EMISOR: `u0` lleva la posicion local (4 bits por eje) y el NIVEL (4 bits); `u1` el COLOR en
// 0x00RRGGBB, el MISMO empaquetado que desempana el far tier (`colMax & 255` = R).

layout (local_size_x = 64) in;

// binding 0 = el registro de emisores del anillo (65 uints por slot: 1 + 2*32).
layout (std430, binding = 0) readonly buffer EmitterData {
    uint emitter[];
};

// binding 1 = la lista compacta. [0] = cuantos hay; despues 8 uints por emisor.
layout (std430, binding = 1) buffer ListData {
    uint lista[];
};

// binding 2 = la rejilla de ocupacion, LA MISMA que lee el campo (voxeles solidos por palabra).
layout (std430, binding = 2) readonly buffer OccupancyData {
    uint words[];
};

// De aqui salen BOX_X/Y/Z, `SLOTS` y `orgRingSlot`, y la oclusion (`orgTransmitencia255`). El
// include se escribe DESPUES del buffer porque sus funciones leen `words[]`. (o_-)
//
// [DELTA] S5-V (2026-11-23): la AUTORIDAD de los datos. El bloom es el consumidor que MAS se ve
// afectado por un slot reciclado: el emisor de la seccion que salio de la caja se proyecta como un
// halo fantasma, y una seccion sin barrer deja pasar el rayo. Con `ORG_OPACO_SIN_DATO` el rayo se
// corta en la primera seccion que no se sabe, y el bit 1 impide leer emisores ajenos. (⌒‿⌒)
#define ORG_VALIDEZ_BINDING 3
#define ORG_VALIDEZ
#define ORG_OPACO_SIN_DATO
#include "organellium_occlusion.glsl"

layout (push_constant) uniform ListPush {
    int orgSecX;
    int orgSecY;
    int orgSecZ;
    float camX;
    float camY;
    float camZ;
    float alcance;          // en bloques: mas lejos que esto no aporta halo
    uint tope;              // emisores que caben en la lista
    uint estricta;          // 1 = la oclusion ESTRICTA del campo (`light.field.strictOcclusion`)
} pc;

const uint EMITTER_UINTS = 129u;   // [DELTA] S5-P1: 1 + 2*64 (SectionEmitters: 32 puntuales + 32 extendidos)
const uint MAX_EMITTERS = 64u;      // [DELTA] S5-P1: PUNTUAL_MAX + EXTENDIDO_MAX
const uint ENTRADA = 8u;

void main() {
    uint s = gl_GlobalInvocationID.x;
    if (s >= SLOTS) {
        return;
    }
    // [DELTA] S5-V3f (2026-11-23) **LA CENTINELA DE LA LISTA.** El hilo 0 escribe un valor conocido
    // en el ULTIMO uint del buffer (`LISTA_UINTS = 1025` en Java: indices 0..1024; el 1024 no lo usa
    // nadie porque el tope son 128 emisores). El splat lo lee: si NO esta, este dispatch no corrio
    // (descriptor invalido o pase cerrado) y no es que "no hubiera emisores". Sin separar esas dos
    // cosas se pierden corridas enteras. (x_x)
    if (s == 0u) {
        lista[1024] = 0xBEEFu;
        // [DELTA] S5-V3h: LA CAMARA tal como llega al shader. El biseccto dice que el ALCANCE rechaza
        // los 30 emisores que la CPU ve: si esto sale 0, el push constant de la lista no llego. (x_x)
        lista[1023] = uint(pc.camY);
    }
    // [DELTA] S5-V3f (2026-11-23) **EL DECODIFICADOR: los numeros, no el color.**
    // El instrumento `forma = 4` pinta TRES numeros en el atlas (con la ganancia a 1.0 se leen
    // directos del PNG, 0..255):
    //   R = nivel del primer emisor / 15   (0 = el registro trae nivel 0: empaquetado)
    //   G = (distancia a la camara)^2 / alcance^2   (255 = FUERA de alcance)
    //   B = alcance / 128                  (0 = el push constant no llego)
    // Asi "no hay bloom" se convierte en un numero por canal en UNA corrida. Los tres se acumulan con
    // atomicMax (idempotente: no hay carrera contra el cero del fill, que es lo que pasaria con un
    // atomicMin). El canal G se guarda INVERTIDO (255 - g) por eso. (o_-)
    if (s == 0u) {
        lista[1022] = 0u;
    }
    // [DELTA] S5-V3 (2026-11-23): si el registro de este slot no es de la seccion que le toca, no se
    // lee: sus emisores son de la seccion que SALIO de la caja (el halo fantasma). (x_x)
    if (!orgSlotValido(int(s), 2u)) {
        return;
    }
    // [DELTA] S5-V3h (2026-11-23) **LOS CONTADORES DEL BISECTO** (instrumento, indices 1020..1023:
    // caen en la entrada 127, solo se pisan si la lista se llena). El splat los pinta en `forma=5`:
    //   R = slots que pasan la VALIDEZ   G = emisores de esos slots
    //   B = los que pasan el ALCANCE     (y `lista[1023]` = los que pasan la OCLUSION)
    // Con `enAlcance=30` en la CPU y `lista[0]=0` en la GPU, esto dice CUAL de las dos puertas los
    // tira. (o_-)
    atomicAdd(lista[1020], 1u);
    atomicAdd(lista[1021], min(emitter[s * EMITTER_UINTS], MAX_EMITTERS));
    uint count = min(emitter[s * EMITTER_UINTS], MAX_EMITTERS);
    if (count == 0u) {
        return;
    }

    // EL DESPEJE, con las constantes del include (nada de 16/4/15 cableados: landmine 175).
    int si = int(s);
    int lx = si % BOX_X;
    int lz = (si / BOX_X) % BOX_Z;
    int ly = (si / (BOX_X * BOX_Z)) % BOX_Y;
    ivec3 org = ivec3(pc.orgSecX, pc.orgSecY, pc.orgSecZ);
    // [DELTA] S5-L128: la caja ya NO es potencia de dos (20) => el `& mascara` COLISIONA. El slot
    // guarda `seccion mod BOX` por eje y se reconstruye con el modulo (positivo) del include. (x_x)
    ivec3 sec = org + ivec3(
        ((lx - orgModCaja(org.x, BOX_X)) + BOX_X) % BOX_X,
        ((ly - orgModCaja(org.y, BOX_Y)) + BOX_Y) % BOX_Y,
        ((lz - orgModCaja(org.z, BOX_Z)) + BOX_Z) % BOX_Z);

    vec3 cam = vec3(pc.camX, pc.camY, pc.camZ);
    ivec3 camBlk = ivec3(floor(cam));

    for (uint e = 0u; e < count; e++) {
        uint u0 = emitter[s * EMITTER_UINTS + 1u + e * 2u];
        uint u1 = emitter[s * EMITTER_UINTS + 2u + e * 2u];
        int level = int((u0 >> 12u) & 15u);
        if (level <= 0) {
            continue;
        }
        ivec3 local = ivec3(int(u0 & 15u), int((u0 >> 4u) & 15u), int((u0 >> 8u) & 15u));
        ivec3 bloque = sec * 16 + local;
        // EL CENTRO DEL BLOQUE (+0.5) y no su esquina: con la esquina la proyeccion se va medio
        // bloque y en un halo de 10 px eso es un cuarto del radio. (o_-)
        vec3 p = vec3(bloque) + 0.5;
        vec3 rel = p - cam;
        if (dot(rel, rel) > pc.alcance * pc.alcance) {
            continue;
        }
        atomicAdd(lista[1022], 1u);

        // LA LINEA DE VISTA: del OJO al emisor, por la misma rejilla que la luz.
        uint tr = orgTransmitencia255(camBlk, bloque, org, pc.estricta != 0u);
        if (tr == 0u) {
            continue;                   // tapado del todo: no hay halo que dar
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
        // La VISIBILIDAD (0..1): el splat multiplica el halo por ella => tapado a medias, halo
        // flojo; tapado del todo, ni entra en la lista. (o_-)
        lista[b + 5u] = floatBitsToUint(float(tr) / 255.0);
    }
}
