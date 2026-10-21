// [DELTA] P8-bis (2026-10-21): LA SOMBRA DE LAS ENTIDADES, A RESOLUCION DE BLOQUE (lectura).
//
// QUE ES: el factor de sombra de un punto del mundo, leído del atlas de sombra (1 byte por BLOQUE).
//
// POR QUE UN INCLUDE APARTE (y no dentro de `organellium_field.glsl`): el que lee la sombra es el
// VERTEX (el terreno compone la luz ahi); el fragment no la necesita => no se le mete el sampler
// (cada sampler en el descriptor set es un binding mas del pipeline).
//
// EL LAYOUT (espejo EXACTO del compute `basic/field_shadow/field_shadow.csh`):
//   - 256 tiles (el ANILLO: `orgRingSlot`), cada tile = 64x64 texeles;
//   - cada tile = una seccion de 16^3 BLOQUES: 16 rebanadas de z en una rejilla de 4x4 de 16x16;
//   - el atlas entero = 1024 x 1024 texeles (1 MB).
// Si divergen del compute, la sombra sale CORRIDA (un bloque) => el sintoma es "la sombra no cuadra
// con el mob" => mira primero estas dos formulas.
//
// POR QUE UN TEXELFETCH Y NO UN `texture()`: el atlas es un ATLAS (tiles de zonas distintas del
// mundo pegados) => el filtrado lineal sangreria entre tiles (la sombra de una seccion se
// mezclaria con la de la vecina). El `texelFetch` no filtra => el borde lo interpola el RASTERIZADOR
// (el vertice es una esquina de bloque => el borde de la sombra se suaviza en 1 bloque, sin sangrado).
//
// LA ATENUACION va YA APLICADA en el atlas (el compute escribe `k`, no 0/1) => aqui no hace falta
// ningun uniforme extra: el factor es `1 - sh`.

/**
 * El factor de sombra en un punto del mundo (1 = sin sombra; menos de 1 = en la sombra).
 *
 * `blockWorld` = la posicion RELATIVA A LA CAMARA (la misma que usa `orgFieldMask`: el vertex
 * trabaja en ese espacio) => la caja del campo tambien esta en ese espacio => el bloque se
 * localiza sin pasar por coordenadas absolutas (que a 30 millones de bloques pierden precision).
 */
float orgEntityShadow(vec3 blockWorld) {
    if (u_OrgField.w <= 0.0) {
        return 1.0;                       // el campo esta apagado => sin sombra
    }
    vec3 rel = blockWorld - u_OrgField.xyz;       // la posicion relativa a la caja
    vec3 ext = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
    if (rel.x < 0.0 || rel.y < 0.0 || rel.z < 0.0) {
        return 1.0;
    }
    if (rel.x >= ext.x || rel.y >= ext.y || rel.z >= ext.z) {
        return 1.0;                       // fuera de la caja: sin dato => sin sombra
    }
    // El epsilon (1/4096 de bloque): el mismo criterio que `orgFieldMask` (un vertice exactamente en
    // un borde de bloque tiene que caer SIEMPRE del mismo lado).
    ivec3 l = ivec3(floor(rel + (1.0 / 4096.0)));
    // La seccion de la CAJA (0..BOX-1) y la del MUNDO (el anillo depende de la seccion de mundo).
    ivec3 boxSec = l >> 4;
    ivec3 worldSec = ivec3(u_OrgFieldSec.xyz) + boxSec;
    ivec3 ls = l - (boxSec << 4);         // la posicion dentro de la seccion (0..15)
    int slot = orgRingSlot(worldSec);
    int tileX = slot % 16;
    int tileY = slot / 16;
    int slice = ls.z;
    ivec2 texel = ivec2(tileX * 64 + (slice / 4) * 16 + ls.x,
                        tileY * 64 + (slice % 4) * 16 + ls.y);
    float sh = texelFetch(Sampler10, texel, 0).r;   // 0 = sin sombra; k = la atenuacion
    return 1.0 - sh;
}
