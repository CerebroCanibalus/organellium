// [DELTA] Organellium (2026-10-19) - EL CAMPO DE IRRADIANCIA: muestreo compartido (vertex + fragment).
//
// POR QUE ESTE ARCHIVO (y no el codigo duplicado en cada .fsh): a partir de C2c el campo se muestrea
// en el VERTEX (como el smooth lighting de vanilla) y el fragment solo lo usa para el modo debug. El
// codigo tiene que ser EXACTAMENTE el mismo en los dos shaders: si el vertex y el fragment muestrean
// distinto, la luz se ve corrida respecto de lo que dice la sonda.
//
// EL CAMPO, en una frase: un volumen de irradiancia RGB (1 muestra cada 2 bloques) con la luz que
// llega de los emisores, con oclusion propia y fade largo. El lightmap de vanilla se queda con el CIELO.
//
// LA REGLA QUE ARREGLA "LA LUZ SE VE CUADRADA": el campo se aplica POR VERTICE (el smooth lighting de
// vanilla promedia la luz en las esquinas de cada cara; nuestro campo se interpola en el vertice y se
// interpola en la cara => el mismolooked suave) y NO se modula por el AO por vertice (que es lo que
// producia los parches con forma de bloque).
//
// OJO: `u_OrgField` tiene que estar declarado ANTES de este include (en el UBO de cada etapa).

const int ORG_BOX_X = 8;
const int ORG_BOX_Y = 4;
const int ORG_BOX_Z = 8;

// Media resolucion: 8 muestras por eje de seccion => 1 muestra cada 2 bloques. No es un compromiso: es
// la resolucion EFECTIVA del smooth lighting de vanilla, que promedia 4 voxeles por vertice.
const int FIELD_LATTICE = 8;

// Atlas 2D (1024 x 128 texeles). El vendor no tiene texturas 3D y no hacen falta: la grilla de L1 ya es
// un atlas 2D y el shader ya sabe calcular el tile desde la posicion. Un tile = los 8 cortes de 8x8 de
// la seccion, puestos en fila (por eso TILE_W = 64 y TILE_H = 8).
const int TILE_W = 64;
const int TILE_H = 8;
const int TILES_PER_ROW = 16;

/**
 * Una muestra del campo, por INDICE DE MUESTRA en el espacio de la caja (no del tile).
 * OJO: el parametro NO se puede llamar `sample` -- es palabra RESERVADA en GLSL y el error que da es
 * `unexpected SAMPLE, expecting RIGHT_PAREN` (medido, costo 1 corrida: yo mismo escribi la lista de
 * reservadas en el plan y despues use una).
 */
vec3 fieldSample(ivec3 smp) {
    ivec3 maxSample = ivec3(ORG_BOX_X * FIELD_LATTICE - 1, ORG_BOX_Y * FIELD_LATTICE - 1,
                            ORG_BOX_Z * FIELD_LATTICE - 1);
    smp = clamp(smp, ivec3(0), maxSample);
    ivec3 sec = smp >> 3;                          // 8 muestras por eje de seccion
    ivec3 ls = smp & 7;
    int slot = ((sec.y * ORG_BOX_Z) + sec.z) * ORG_BOX_X + sec.x;
    int tileX = slot % TILES_PER_ROW;
    int tileY = slot / TILES_PER_ROW;
    ivec2 texel = ivec2(tileX * TILE_W + ls.y * 8 + ls.x, tileY * TILE_H + ls.z);
    uvec4 t = texelFetch(Sampler6, texel, 0);
    return vec3(t.rgb) / 255.0;
}

/**
 * El campo en un punto del mundo.
 *   rgb = la luz del campo (0 si no hay dato)
 *   a   = 1 DENTRO de la caja, 0 fuera, y en el BORDE un fade suave (0..1) => el paso a la luz de
 *         vanilla (fuera de la caja) no es un corte, es una transicion.
 *
 * POR QUE EL FADE: el campo tiene un borde duro (la caja) y el motor de luz de vanilla tiene otro (los
 * 15 bloques de la antorcha). Si se cambian de golpe, se ve un ANILLO. Con el fade, la zona se
 * equlibra entre las dos autoridades y el anillo no existe.
 */
vec4 orgFieldMask(vec3 blockWorld) {
    if (u_OrgField.w <= 0.0) {
        return vec4(0.0);
    }
    vec3 local = floor(blockWorld) - u_OrgField.xyz;
    if (local.x < 0.0 || local.y < 0.0 || local.z < 0.0) {
        return vec4(0.0);
    }
    vec3 ext = vec3(float(ORG_BOX_X * 16), float(ORG_BOX_Y * 16), float(ORG_BOX_Z * 16));
    if (local.x >= ext.x || local.y >= ext.y || local.z >= ext.z) {
        return vec4(0.0);              // fuera de la caja: sin dato => sin aporte (mejor que inventar luz)
    }
    // Fade del borde: 8 bloques. Es lo que hace que la transicion campo -> vanilla sea continua.
    float edge = min(min(min(local.x, ext.x - local.x), min(local.y, ext.y - local.y)),
                      min(local.z, ext.z - local.z));
    float fade = clamp(edge / 8.0, 0.0, 1.0);

    ivec3 l = ivec3(local);
    ivec3 s0 = l >> 1;                             // indice de la muestra (2 bloques cada una)
    vec3 fr = vec3(l - (s0 << 1)) * 0.5;           // fraccion dentro de la celda: 0 o 0.5
    vec3 light = vec3(0.0);
    for (int dz = 0; dz <= 1; dz++) {
        for (int dy = 0; dy <= 1; dy++) {
            for (int dx = 0; dx <= 1; dx++) {
                float w = (dx == 0 ? 1.0 - fr.x : fr.x)
                        * (dy == 0 ? 1.0 - fr.y : fr.y)
                        * (dz == 0 ? 1.0 - fr.z : fr.z);
                light += w * fieldSample(s0 + ivec3(dx, dy, dz));
            }
        }
    }
    return vec4(light, fade);
}
