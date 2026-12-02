// [DELTA] P8-bis (2026-10-21): LA SOMBRA DE LAS ENTIDADES, A RESOLUCION DE BLOQUE (lectura).
//
// QUE ES: el factor de sombra de un punto del mundo, leído del atlas de sombra (1 byte por BLOQUE).
//
// POR QUE UN INCLUDE APARTE (y no dentro de `organellium_field.glsl`): el que lee la sombra es el
// VERTEX (el terreno compone la luz ahi); el fragment no la necesita => no se le mete el sampler
// (cada sampler en el descriptor set es un binding mas del pipeline).
//
// EL LAYOUT (espejo EXACTO del compute `basic/field_shadow/field_shadow.csh`):
//   - 256 tiles (el ANILLO: `orgRingSlot`), cada tile = GRID*SUB texeles de lado;
//   - cada tile = una seccion de 16^3 BLOQUES (o de (16N)^3 SUB-bloques, con N = el lattice):
//     las rebanadas de z (16N) en una rejilla de GRID x GRID de (16N) x (16N), con GRID = ceil(sqrt(16N));
//   - el atlas entero = 16 * GRID * 16N de lado (N=1 => 1024 x 1024 = 1 MB; N=2 => 3072 = 9,4 MB;
//     N=4 => 8192 = 67 MB).
// Si divergen del compute, la sombra sale CORRIDA (un bloque) => el sintoma es "la sombra no cuadra
// con el mob" => mira primero estas dos formulas.
//
// EL LATTICE (N) lo trae el `.w` de `u_OrgFieldSec` (que era un 0 de relleno): lo escribe
// `OrganelliumField.setOrigin` => los dos lados (el UBO del vertex y el del fragment) o ninguno.
// Si N valiera 0 (por un descuido), el shader cae a 1 (el layout de antes) en vez de dividir por cero.
//
// POR QUE UN TEXELFETCH Y NO UN `texture()`: el atlas es un ATLAS (tiles de zonas distintas del
// mundo pegados) => el filtrado lineal sangreria entre tiles (la sombra de una seccion se
// mezclaria con la de la vecina). El `texelFetch` no filtra => el borde lo interpola el RASTERIZADOR
// (el vertice es una esquina de bloque => el borde de la sombra se suaviza en 1 bloque, sin sangrado).
//
// LA ATENUACION va YA APLICADA en el atlas (el compute escribe `k`, no 0/1) => aqui no hace falta
// ningun uniforme extra: el factor es `1 - sh`.

// [DELTA] LUMINA PERF (2026-12-02): LAS FILAS DEL ATLAS DE SOMBRA, CON LA MISMA RESERVA QUE EL ATLAS.
//
// POR QUE AQUI Y NO SOLO EN `organellium_atlas.glsl`: el VERTEX del terreno NO puede incluir el atlas
// (ese include define `orgRingSlot` y `orgModCaja`, que `organellium_field.glsl` ya trae: seria una
// segunda definicion y no compila). Asi que este fichero lleva su propia reserva; el valor bueno es el
// que inyecta Java (`ORG_SOMBRA_FILAS`) y el 90 solo existe para las compilaciones sin defines.
// La puerta `CajaInyectadaTest` exige que las DOS reservas digan lo mismo que `SHADOW_TILES_ROW`.
#ifndef ORG_SOMBRA_FILAS
#define ORG_SOMBRA_FILAS 90
#endif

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
    // [DELTA] P8-ter (2026-10-21): EL LATTICE (los sub-bloques por bloque: 1, 2 o 4). El `.w` de
    // `u_OrgFieldSec` lo escribe `OrganelliumField.setOrigin` (era un 0 de relleno).
    //
    // [DELTA] LUMINA PERF (2026-12-02): **N = 0 SIGNIFICA "SOMBRAS DE ENTIDAD APAGADAS".**
    //
    // MEDIDO: con las sombras apagadas (el default) el campo pedia igualmente un atlas de
    // 46.080 x 46.080 = 2.025 MB, porque el tamano sale del lattice y de las filas (90), no de si el
    // pase corre. Ahora Java pone N = 0 y la imagen es de 1x1: aqui se sale ANTES de tocar el atlas.
    // Antes, un 0 caia a N = 1 "por si el flag no llego"; eso mantenia el `texelFetch` sobre una
    // imagen que ya no existe. Sin sombra es la respuesta correcta para un pase apagado. (x_x)
    int N = int(u_OrgFieldSec.w + 0.5);
    if (N < 1) {
        return 1.0;                       // apagado => sin sombra, sin muestrear
    }
    int SUB = 16 * N;                     // los sub-bloques por eje en una seccion
    int GRID = int(ceil(sqrt(float(SUB))));   // la rejilla de rebanadas (4, 6, 8)
    int TILE = GRID * SUB;                // el tile = una seccion de sub-bloques
    vec3 rel = blockWorld - u_OrgField.xyz;       // la posicion relativa a la caja
    vec3 ext = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
    if (rel.x < 0.0 || rel.y < 0.0 || rel.z < 0.0) {
        return 1.0;
    }
    if (rel.x >= ext.x || rel.y >= ext.y || rel.z >= ext.z) {
        return 1.0;                       // fuera de la caja: sin dato => sin sombra
    }
    // El epsilon (1/4096 de bloque): el mismo criterio que `orgFieldMask` (un vertice exactamente en
    // un borde de bloque tiene que caer SIEMPRE del mismo lado). Aqui va en unidades de SUB-BLOQUE
    // (con N=4 el sub-bloque es de 1/4 de bloque => el epsilon sigue siendo una fraccion minima).
    ivec3 sb = ivec3(floor(rel * float(N) + (1.0 / 4096.0)));
    // La seccion de la CAJA (0..BOX-1) y la del MUNDO (el anillo depende de la seccion de mundo).
    // OJO: en unidades de SUB-BLOQUE => la seccion es `sb / SUB` (no `sb >> 4`).
    ivec3 boxSec = sb / SUB;
    ivec3 worldSec = ivec3(u_OrgFieldSec.xyz) + boxSec;
    ivec3 ls = sb - boxSec * SUB;         // la posicion dentro de la seccion (0..SUB-1)
    int slot = orgRingSlot(worldSec);
    // [DELTA] LUMINA PERF (2026-12-02): LAS FILAS SON LAS DEL ATLAS (`SHADOW_TILES_ROW`), NO 32.
    //
    // Estaba escrito `slot % 32` / `slot / 32` (la caja vieja de 1.024 secciones = 32x32 tiles).
    // Con la caja de 20 son 90 filas en Java y 32 aqui: el `texelFetch` caia en el tile de OTRA
    // seccion, asi que la sombra se leia corrida (y solo se notaba con el pase encendido, que hoy
    // no es el default). Ahora el numero sale del MISMO define que usa el compute (`ORG_SOMBRA_FILAS`).
    int tileX = slot % ORG_SOMBRA_FILAS;
    int tileY = slot / ORG_SOMBRA_FILAS;
    int slice = ls.z;
    ivec2 texel = ivec2(tileX * TILE + (slice / GRID) * SUB + ls.x,
                        tileY * TILE + (slice % GRID) * SUB + ls.y);
    float sh = texelFetch(Sampler10, texel, 0).r;   // 0 = sin sombra; k = la atenuacion
    return 1.0 - sh;
}
