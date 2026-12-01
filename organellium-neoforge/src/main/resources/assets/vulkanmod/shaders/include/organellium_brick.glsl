// [DELTA] (2026-11-15) - LUMINA DISPERSA: EL CONTRATO DE LA CLAVE Y EL SLOT, EN GLSL.
//
// ESTE FICHERO ES UN ESPEJO de `BrickPool` (Java): la MISMA mezcla y el MISMO empaquetado tienen que dar
// el mismo numero en los dos lados, o el vertice busca el brick en otro slot y no lo encuentra AUNQUE ESTE
// ESCRITO (la clase de fallo del indice del tile, landmine 111: no da error, da luz que no aparece).
//
// **DEPENDE DE `organellium_brick_atlas.glsl`** (usa `orgBrickTagTexel` y `orgBrickTagDe`): incluir el
// atlas PRIMERO.
//
// ======================= LO QUE CAMBIO EL 2026-11-15 =======================
//
// Aqui vivia la consulta a una TABLA de 2 MB (`clave -> entrada -> slot`). **SE ELIMINO**, porque el
// dibujo del terreno solo tiene 12 slots de textura y los 12 estan ocupados: no habia hueco para la tabla
// Y el atlas a la vez. Ahora el slot se CALCULA con el hash y el atlas lleva su propia etiqueta.
//
// QUE HACE CADA COSA:
//   orgBrickClave  : de coordenadas de brick (8 bloques) RELATIVAS a la ventana, a la clave de 27 bits.
//   orgBrickHash   : FNV-1a de 32 bits sobre los tres ejes + avalancha (envuelve igual que un `int`).
//   orgBrickSlotDe : el slot. Una funcion de la clave: no hay estado que publicar ni que desincronizar.
//   orgBrickEtiqueta: los 20 bits que el brick guarda para saber de quien es (nunca el valor reservado).
//   orgBrickTiene  : la consulta entera: calcula el slot, lee su tag y lo compara.
//
// ASCII puro. (o_-)

// ---- ESPEJO de BrickPool ----
const uint BRICK_BITS_EJE = 9u;
const uint BRICK_MASCARA_EJE = 511u;
const uint BRICK_LIMITE_EJE = 256u;
const uint BRICK_BITS_SLOT = 12u;
const uint BRICK_MASCARA_SLOT = 4095u;
const uint BRICK_MASCARA_ETIQUETA = 1048575u;   // 2^20 - 1

/**
 * El valor RESERVADO: ninguna clave lo produce (`etiquetaDe` lo remapea). Es lo que hace que un atlas sin
 * escribir -o el BLANCO que sirve el vendor en un slot sin enlazar- NUNCA case. Si fuera un valor valido
 * habria vertices leyendo "brick bueno" de un texel que no es de nadie: luz de otro sitio, sin error.
 */
const uint BRICK_TAG_INVALIDO = 1048575u;

/**
 * [DELTA] LUMINA 2.0 P6-quater (2026-11-18): LA DIVISION FLOOR POR EL LADO DEL BRICK (8).
 *
 * <p><b>POR QUE NO UN `>>`:</b> el desplazamiento de un entero con signo depende de la
 * implementacion en GLSL, y el mundo tiene coordenadas NEGATIVAS. Aqui el valor tiene que ser el
 * MISMO que `Math.floorDiv`/`Math.floorMod` de Java (espejo de `BrickPool`): si el `-1` cae en el
 * brick `0` en vez del `-1`, la mitad del mundo leeria el brick de al lado. Es la MISMA razon por la
 * que `organellium_atlas.glsl` tiene `orgSectionOf` en vez de un `>>`.</p>
 */
int orgBrickDiv(int v) {
    return (v >= 0) ? (v >> 3) : -(((-v) + 7) >> 3);
}

/** El resto POSITIVO (0..7) de esa misma division. ESPEJO de `Math.floorMod`. (o_-) */
int orgBrickMod(int v) {
    return v - orgBrickDiv(v) * 8;
}

/** Esta el brick DENTRO de la ventana? (espejo de `claveDe` devolviendo CLAVE_FUERA). (o_-) */
bool orgBrickDentro(ivec3 b) {
    // [DELTA] (2026-11-16) SIEMPRE DENTRO: la clave da la vuelta cada 512 bricks y ya no se rechaza nada
    // (con ventana, un mundo a mas de 2048 bloques del origen dejaba la feature INERTE: medido, paquetes=0
    // en una partida entera). Se conserva la funcion para que el llamador siga leyendose igual.
    return true;
}

/** La clave de un brick (8 bloques) relativa a la ventana (+-256 bricks = +-2048 bloques). (o_-) */
uint orgBrickClave(ivec3 b) {
    uint x = uint(b.x + int(BRICK_LIMITE_EJE)) & BRICK_MASCARA_EJE;
    uint y = uint(b.y + int(BRICK_LIMITE_EJE)) & BRICK_MASCARA_EJE;
    uint z = uint(b.z + int(BRICK_LIMITE_EJE)) & BRICK_MASCARA_EJE;
    return (x << (2u * BRICK_BITS_EJE)) | (y << BRICK_BITS_EJE) | z;
}

/** FNV-1a de 32 bits sobre los tres ejes + avalancha final. ESPEJO de `BrickPool.mezclar`. (o_-) */
uint orgBrickHash(uint clave) {
    uint x = (clave >> (2u * BRICK_BITS_EJE)) & BRICK_MASCARA_EJE;
    uint y = (clave >> BRICK_BITS_EJE) & BRICK_MASCARA_EJE;
    uint z = clave & BRICK_MASCARA_EJE;
    uint h = 0x811C9DC5u;                       // FNV-1a offset basis
    h = (h ^ x) * 0x01000193u;
    h = (h ^ y) * 0x01000193u;
    h = (h ^ z) * 0x01000193u;
    h ^= h >> 15u;
    h *= 0x2C1B3C6Du;
    h ^= h >> 12u;
    return h;
}

/** El SLOT de una clave. ESPEJO de `BrickPool.slotDe`: una funcion, no una consulta. (o_-) */
uint orgBrickSlotDe(uint clave) {
    return orgBrickHash(clave) & BRICK_MASCARA_SLOT;
}

/** La etiqueta de una clave (20 bits, nunca el valor reservado). ESPEJO de `BrickPool.etiquetaDe`. */
uint orgBrickEtiqueta(uint clave) {
    uint e = (orgBrickHash(clave) >> 12u) & BRICK_MASCARA_ETIQUETA;
    return e == BRICK_TAG_INVALIDO ? BRICK_TAG_INVALIDO - 1u : e;
}

/**
 * LA CONSULTA: clave -> slot (hash) -> su tag -> coincide?
 *
 * <p>Una lectura de 4 bytes para decidir, y luego las que haga falta para la luz. Si devuelve `false`, el
 * llamador tiene que usar el COMPOSITO viejo (`Sampler6`): el brick de esa clave no esta al dia (nunca se
 * horneo, o el hash lo desplazo a un slot que hoy ocupa otra seccion). Nunca se lee luz ajena.</p>
 *
 * <p>Va al FINAL por lo de siempre: GLSL exige declaracion antes de uso.</p>
 */
bool orgBrickTiene(usampler2D atlas, uint clave, out uint slot) {
    slot = orgBrickSlotDe(clave);
    uint tag = orgBrickTagDe(texelFetch(atlas, orgBrickTagTexel(slot), 0));
    return tag == orgBrickEtiqueta(clave);
}
