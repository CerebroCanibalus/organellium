#version 450
#include "organellium_layout.glsl"

// [DELTA] LUMINA 2.0 P6-bis (2026-11-18): **LA GI QUE VIAJA (el ping-pong sobre el compuesto).**
//
// QUE HACE: una iteracion de la difusion de 4.5 por frame. Para cada muestra:
//
//     gi(p) = (K/6) * SUMA sobre los 6 vecinos SOLIDOS de ( compuesto_ANTERIOR(n) * reflectancia(n) )
//             * permiso(p)
//
// POR QUE LEE EL COMPUESTO Y NO EL HORNEADO (esto es P6-bis): el rebote de F15 leia `fieldA` (la luz
// DIRECTA), asi que no podia viajar mas de UN bloque: la GI aparecia como un borde de 1 bloque pegado
// a la superficie iluminada. Leyendo el COMPUESTO del frame anterior -que ya lleva la GI de antes- la
// luz indirecta AVANZA UN BLOQUE POR FRAME hasta llenar el pasillo. Es la difusion de Jacobi del plan.
//
// POR QUE CONVERGE (y no se autoalimenta): es una MEDIA sobre 6 vecinos (no una suma) con
// `K = 0,25` y la reflectancia <= 1 => el radio espectral del operador es <= K < 1, asi que la serie
// geometrica esta acotada por `directa * (1 + K/(1-K))` = +33 % como MAXIMO en una sala cerrada. La
// puerta `ReboteFinoTest.laGiPropagaYConverge` lo mide (G5 y G6).
//
// DONDE SE RECIBE (el PERMISO) Y POR QUE ES `baked.a != 0`: la GI es el rebote de NUESTRA luz, asi que
// vive dentro de NUESTRA autoridad. La cobertura dice "hay un emisor al alcance de esta muestra" y se
// marca ANTES de la oclusion, o sea que incluye las esquinas EN SOMBRA: ahi esta el valor (la pared
// iluminada rebota a la esquina que la luz no alcanza).
//
// MEDIDO (18-11, y es un defecto que costo una corrida): con el permiso INVERTIDO (`baked.a == 0`) la
// GI escribia el ALFA de la muestra -la autoridad de la composicion- en sitios donde antes mandaba la
// LUZ DE BLOQUE DE VANILLA, y como la GI vale un 7 % de un nivel, el pasillo se OSCURECIO un 20 % con
// el rebote encendido. La GI no puede reclamar autoridad: se suma a lo que ya es nuestro.
//
// LA REFLECTANCIA ES ESCALAR (P6): luma del `MapColor`. El material decide CUANTO devuelve; el TONO
// lo pone la luz. Un vecino de AIRE tiene albedo 0 => no aporta (no hace falta preguntar por la
// ocupacion: la seccion de aire tiene reflectancia 0 por construccion).

layout (local_size_x = 64) in;

// 0 = el COMPUESTO del frame anterior (lo que lee el vertex: directa + far + GI de antes).
layout (binding = 0, rgba8ui) readonly uniform uimage2D compuesto;
// 1 = el HORNEADO (solo su ALFA: la cobertura del near tier => el permiso).
layout (binding = 1, rgba8ui) readonly uniform uimage2D campoA;
// 2 = el ALBEDO por bloque (la reflectancia escalar; ver `SectionAlbedo`).
layout (binding = 2, rgba8ui) readonly uniform uimage2D albedo;
// 3 = LA GI de este frame (la lee el splat y la vuelve a leer este kernel en el frame siguiente).
layout (binding = 3, rgba8ui) writeonly uniform uimage2D giOut;

// La mascara de tiles validos, en el binding que diga el include.
#define ORG_MASK_BINDING 4

#include "organellium_atlas.glsl"
#include "organellium_mask.glsl"

layout (push_constant) uniform GiPush {
    int orgX;
    int orgY;
    int orgZ;
    // El peso en punto fijo 0..255 (ESPEJO de `PaseLuz.REBOTE_FINO_K`, 255 = 1,00). 0 = apagado.
    uint k255;
    // [DELTA] LUMINA 2.0 P6-quater (2026-11-18): EL SALTO DE 4 BLOQUES (255 = 1,00; 0 = apagado: el
    // kernel queda EXACTAMENTE como el de P6-bis, que es lo que hace de la perilla un A/B de verdad).
    uint salto255;
    // [DELTA] LUMINA 2.0 (2026-11-18): AQUI VIVIA `saltoMax255` (el tope del salto, 26/255). Se FUE con
    // la inyeccion: el salto es ahora un termino mas de la misma media (pesos que suman 1), asi que su
    // aporte ya no puede superar lo que transporta y un tope solo recortaria el alcance. Un knob menos.
    // [DELTA] LUMINA 2.0 (2026-11-18): **LA MAGNITUD DE LA GI, EN CALIENTE** (255 = 1,00). Es el
    // `GI_ESCALA` de la composicion, pero como PUSH CONSTANT para poder elegir el preset con el OJO en
    // la misma sesion (`/organellium lumina escala 40|60|75|100`) en vez de con un commit y una corrida.
    // Se aplica AQUI y no en el splat para no tocar su push (que ya esta lleno: 16 uints, con gate).
    uint escala255;
} pc;

// Los 6 vecinos de CARA, en el MISMO orden que el splat y que `PaseLuz.reboteFino`.
const ivec3 VECINO[6] = ivec3[6](
        ivec3(1, 0, 0), ivec3(-1, 0, 0), ivec3(0, 1, 0),
        ivec3(0, -1, 0), ivec3(0, 0, 1), ivec3(0, 0, -1));

/** La luma del albedo: la reflectancia escalar (MISMOS pesos que `PaseLuz.reflectancia`). */
const vec3 LUMA = vec3(0.299, 0.587, 0.114);

/**
 * [DELTA] LUMINA 2.0 P6-quater (2026-11-18): **EL TEXEL DE UN BLOQUE CUALQUIERA DE LA CAJA.**
 *
 * <p>El bucle de 1 bloque de abajo lleva su decode EN LINEA (es el camino medido de P6-bis y no se
 * toca). El salto necesita resolver bloques a 1..4 de distancia, que caen en OTRAS secciones (y con el
 * anillo, en otro tile): esta es la MISMA cuenta (`orgSectionOf` + `orgRingSlot` + `orgTileTexel`) en
 * UNA funcion, para que el salto no invente una segunda formula de indice (landmine 111: la luz de una
 * seccion escrita en el tile de otra y el sintoma es "la luz aparece corrida").</p>
 *
 * <p>Devuelve false si el bloque cae fuera de la caja o su tile no esta horneado: el llamador NO
 * inventa luz ahi (es la misma regla que el vecino del bucle fino).</p>
 */
bool orgMuestraGi(ivec3 wblk, ivec3 org, out ivec2 tx) {
    ivec3 sec = ivec3(orgSectionOf(wblk.x), orgSectionOf(wblk.y), orgSectionOf(wblk.z));
    ivec3 rel = sec - org;
    if (rel.x < 0 || rel.x >= BOX_X || rel.y < 0 || rel.y >= BOX_Y
            || rel.z < 0 || rel.z >= BOX_Z) {
        return false;
    }
    int slot = orgRingSlot(sec);
    if (!tileValido(slot)) {
        return false;
    }
    tx = orgTileTexel(slot, wblk.x - sec.x * LATTICE, wblk.y - sec.y * LATTICE,
            wblk.z - sec.z * LATTICE);
    return true;
}

void main() {
    ivec3 boxPos = ivec3(gl_WorkGroupID.xyz);
    if (boxPos.x >= BOX_X || boxPos.y >= BOX_Y || boxPos.z >= BOX_Z) {
        return;
    }
    ivec3 org = ivec3(pc.orgX, pc.orgY, pc.orgZ);
    ivec3 sec = org + boxPos;                 // la seccion de MUNDO de esta celda
    int slot = orgRingSlot(sec);
    if (slot >= int(SLOTS)) {
        return;
    }
    int tileX = orgTileX(slot, TILES_PER_ROW);
    int tileY = orgTileY(slot, TILES_PER_ROW);

    for (uint s = gl_LocalInvocationID.x; s < SAMPLES_PER_SECTION; s += 64u) {
        // El decode sigue la MISMA constante que el horneado (`organellium_atlas.glsl`).
        int lx = int(s & uint(LATTICE_MASK));
        int lz = int((s >> uint(LATTICE_LOG)) & uint(LATTICE_MASK));
        int ly = int((s >> uint(2 * LATTICE_LOG)) & uint(LATTICE_MASK));
        ivec3 blk = sec * 16 + ivec3(lx, ly, lz) * SAMPLE_STEP;
        ivec2 texel = ivec2(tileX * TILE_W + ly * LATTICE + lx, tileY * TILE_H + lz);

        // EL PERMISO: la GI se RECIBE donde nuestro campo tiene la autoridad (cobertura), incluidas
        // las muestras EN SOMBRA (la cobertura se marca antes de la oclusion). Fuera de la cobertura
        // manda vanilla y la GI no debe reclamar nada.
        uvec4 baked = tileValido(slot) ? imageLoad(campoA, texel) : uvec4(0u);
        float permiso = (baked.a != 0u) ? 1.0 : 0.0;
        if (permiso <= 0.0) {
            imageStore(giOut, texel, uvec4(0u));
            continue;
        }

        vec3 suma = vec3(0.0);
        for (int n = 0; n < 6; n++) {
            ivec3 nv = blk + VECINO[n];
            ivec3 nsec = ivec3(orgSectionOf(nv.x), orgSectionOf(nv.y), orgSectionOf(nv.z));
            ivec3 nrel = nsec - org;
            if (nrel.x < 0 || nrel.x >= BOX_X || nrel.y < 0 || nrel.y >= BOX_Y
                    || nrel.z < 0 || nrel.z >= BOX_Z) {
                continue;                     // el vecino cae fuera de la caja: sin dato
            }
            int nslot = orgRingSlot(nsec);
            if (!tileValido(nslot)) {
                continue;                     // luz del vecino sin hornear: nada que reflejar
            }
            ivec2 ntx = orgTileTexel(nslot, nv.x - nsec.x * LATTICE, nv.y - nsec.y * LATTICE,
                    nv.z - nsec.z * LATTICE);
            vec4 alb = imageLoad(albedo, ntx);
            float refl = dot(alb.rgb, LUMA) / 255.0;
            if (refl <= 0.0) {
                continue;                     // vecino de AIRE (albedo 0): no refleja
            }
            uvec4 luz = imageLoad(compuesto, ntx);     // el compuesto del frame ANTERIOR
            suma += vec3(luz.rgb) * refl;
        }
        // ================== EL SALTO DE 4 BLOQUES (P6-quater) ==================
        //
        // QUE ES: el mismo rebote, pero mirando a CUATRO bloques. La difusion de 1 bloque por frame es
        // fisicamente correcta y NO LLEGA: medido (GiTest), el alcance util son 1-2 bloques y el
        // pasillo sigue negro. Cuatro bloques por frame son cuatro veces el alcance, y el paso corto se
        // queda para el detalle (los dos terminos son la MISMA luz, a dos escalas).
        //
        // LOS 3 BLOQUES INTERMEDIOS TIENEN QUE ESTAR LIBRES (albedo 0 = aire). Sin ese chequeo el
        // salto atraviesa una pared y el sintoma es "hay luz al otro lado del muro", que se diagnostica
        // como fuga del horneado y no lo es. Cuesta 3 lecturas por eje y se paga solo cuando corre.
        //
        // EL TOPE: el salto es un ACENTO (26/255). Sin tope, la difusion de 4 bloques en una caja
        // abierta llena el volumen de un velo uniforme.
        vec3 salto = vec3(0.0);
        if (pc.salto255 != 0u) {
            for (int n = 0; n < 6; n++) {
                bool libre = true;
                for (int k = 1; k <= 3; k++) {
                    ivec2 itx;
                    if (orgMuestraGi(blk + VECINO[n] * k, org, itx)
                            && dot(vec3(imageLoad(albedo, itx).rgb), LUMA) > 0.0) {
                        libre = false;        // hay un SOLIDO en medio: la luz no pasa
                        break;
                    }
                }
                if (!libre) {
                    continue;
                }
                ivec2 ftx;
                if (!orgMuestraGi(blk + VECINO[n] * 4, org, ftx)) {
                    continue;
                }
                float reflLejos = dot(vec3(imageLoad(albedo, ftx).rgb), LUMA) / 255.0;
                if (reflLejos <= 0.0) {
                    continue;                 // la superficie de destino es AIRE: no refleja
                }
                uvec4 luzLejos = imageLoad(compuesto, ftx);   // el compuesto del frame ANTERIOR
                salto += vec3(luzLejos.rgb) / 255.0 * reflLejos;
            }
        }

        // LA MEDIA, CON LAS DOS ESCALAS EN EL MISMO DENOMINADOR (pesos que suman 1).
        //
        // [DELTA] LUMINA 2.0 (2026-11-18, MEDIDO) **EL SALTO ERA UNA INYECCION Y HACIA DIVERGIR LA
        // DIFUSION.** Antes se sumaba APARTE, con su tope (26/255 = 0,102): o sea una FUENTE constante
        // por frame. Con una fuente constante el punto fijo de `gi = K*g*(d+gi) + 0,102` es
        // `0,79*d + 0,18`, asi que la sala subia un escalon de 0,18 y el color se iba a BLANCO: medido
        // en `sala`, +132 % de luma y croma 0,028 con CUALQUIER escala (y la escalera plana: ya estaba
        // saturada en el primer escalon).
        //
        // Un salto de 4 bloques NO es luz nueva: es la MISMA luz que llega antes. Por eso ahora es un
        // TERMINO MAS de la media -`(cerca + lejos) / 12` en vez de `cerca/6 + tope`-, los pesos suman 1
        // y el punto fijo queda `K*g*d/(1-K*g)`: el FISICO, y NO depende del numero de frames ni del
        // alcance. Lo unico que cambia con el salto es por donde viaja (mas rapido, mas lejos por frame).
        // Con eso la magnitud (`escala`) recupera su significado y no hace falta tope.
        // EL PESO DEL SALTO, EXPLICITO Y EN FLUJO: `w` es la fraccion del transporte que va por la via
        // larga (0 = solo el paso fino; 0,5 = un tercio del flujo a 4 bloques). El denominador crece con
        // el -`6*(1+w)`-, asi que los pesos SIEMPRE suman 1 y el punto fijo no depende del salto. Un 12
        // fijo (mitad y mitad) perdia un 10 % de luz cuando medio salto estaba bloqueado por el pilar:
        // medido en `sala`, ab2 +16 % contra ab3 +6 %.
        float wLejos = float(pc.salto255) / 255.0;
        float terminos = 6.0 * (1.0 + wLejos);
        // OJO CON LAS UNIDADES (esto costo una corrida): `suma` esta en 0..255 -viene de `luz.rgb`, que
        // es un uvec4- y `salto` ya esta en 0..1 (se divide al acumular). Se normaliza AQUI, una vez, y
        // el `/255` de la suma NO se puede perder: sin el, el aporte sale 255x y CUALQUIER escala satura
        // (medido: esc20 y esc100 daban la misma luma).
        vec3 transporte = (suma / 255.0 + wLejos * salto) / terminos;
        vec3 valor = transporte * (float(pc.k255) / 255.0) * (float(pc.escala255) / 255.0);
        imageStore(giOut, texel,
                uvec4(uvec3(clamp(valor, vec3(0.0), vec3(1.0)) * 255.0 + 0.5), 255u));
    }
}
