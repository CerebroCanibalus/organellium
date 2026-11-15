// [DELTA] (2026-11-15) - LUMINA DISPERSA: EL CONTRATO DE LA TABLA DE BRICKS, EN GLSL.
//
// ESTE FICHERO ES UN ESPEJO. Cada formula de aqui existe en `BrickPool` (Java) y las dos TIENEN que dar
// el mismo numero para la misma clave, o el vertice busca el brick en otra entrada y no lo encuentra
// AUNQUE ESTE ESCRITO (la clase de fallo del indice del tile, landmine 111: no da error, da luz que no
// aparece). La puerta `BrickContractTest` compara las constantes y las formulas linea a linea.
//
// QUE HACE CADA COSA:
//   orgBrickClave   : de coordenadas de brick (8 bloques) RELATIVAS a la ventana, a la clave de 27 bits.
//   orgBrickHash    : FNV-1a de 32 bits sobre los tres ejes + avalancha (multiplos y xors de `uint`,
//                     que envuelven igual que un `int` de Java).
//   orgBrickEtiqueta: los 20 bits que se guardan en la tabla (no cabe la clave entera con el slot).
//   orgBrickCoincide: la entrada es de esta etiqueta? (una lectura, que es el objetivo).
//   orgBrickSlot    : el slot del atlas que lleva dentro.
//   orgBrickTexel   : de entrada de tabla a texel (1024 x 512 R32_UINT).
//   orgBrickLeer    : la consulta entera en UNA lectura, con el sampler por parametro.
//
// LO QUE NO ESTA AQUI: el `layout(binding = 11) uniform usampler2D`. Eso vive en el pipeline del
// terreno y va con el paso que lo enciende (con su flag y su medida). El sampler se pasa por parametro,
// asi que este include compila ya y la puerta lo vigila desde hoy.
//
// ASCII puro. (o_-)

// ---- ESPEJO de BrickPool (si cambia uno, cambia el otro y la puerta lo exige) ----
const uint BRICK_BITS_EJE = 9u;
const uint BRICK_MASCARA_EJE = 511u;
const uint BRICK_LIMITE_EJE = 256u;
const uint BRICK_MASCARA_TABLA = 524287u;      // 2^19 - 1 entradas
const uint BRICK_BITS_SLOT = 12u;
const uint BRICK_MASCARA_SLOT = 4095u;
const uint BRICK_MASCARA_ETIQUETA = 1048575u;  // 2^20 - 1

// ---- LA TEXTURA: 1024 x 512 R32_UINT = 524288 texeles = UNA PALABRA POR ENTRADA (2 MB) ----
//
// POR QUE R32_UINT Y NO RGBA8_UINT: con un canal de 32 bits `texelFetch(...).r` YA ES la palabra y no
// hay que recomponerla de cuatro canales. Con RGBA8 cada sonda serian tres desplazamientos y un OR, y
// ademas el orden de bytes tendria que casar con el `ByteBuffer` de Java: dos formas de romperse en
// silencio. El formato de 32 bits no tiene esa ambiguedad. (o_-)
const uint BRICK_TABLA_ANCHO = 1024u;
const uint BRICK_TABLA_ALTO = 512u;

/** "No hay brick": el mismo valor que `BrickPool.NO_HAY` (-1 como uint). OJO: NO puede ser 4095,
 *  porque el slot 4095 es VALIDO (el pool tiene 4096). (o_-) */
const uint BRICK_NO_HAY = 4294967295u;

/** El texel de una entrada de la tabla. ESPEJO de `BrickTable.texelX` / `texelY`. (o_-) */
ivec2 orgBrickTexel(uint entrada) {
    return ivec2(int(entrada & (BRICK_TABLA_ANCHO - 1u)), int(entrada >> 10u));
}

/**
 * (la consulta completa `orgBrickLeer` va al FINAL del fichero: GLSL exige declaracion antes de uso)
 */

/** Esta el brick DENTRO de la ventana? (espejo de `claveDe` devolviendo CLAVE_FUERA). (o_-) */
bool orgBrickDentro(ivec3 b) {
    return b.x >= -int(BRICK_LIMITE_EJE) && b.x < int(BRICK_LIMITE_EJE)
        && b.y >= -int(BRICK_LIMITE_EJE) && b.y < int(BRICK_LIMITE_EJE)
        && b.z >= -int(BRICK_LIMITE_EJE) && b.z < int(BRICK_LIMITE_EJE);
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

/** La etiqueta que se guarda en la tabla para una clave (20 bits). (o_-) */
uint orgBrickEtiqueta(uint clave) {
    return (orgBrickHash(clave) >> 12u) & BRICK_MASCARA_ETIQUETA;
}

/** El indice de la entrada de la tabla para una clave. (o_-) */
uint orgBrickEntrada(uint clave) {
    return orgBrickHash(clave) & BRICK_MASCARA_TABLA;
}

/** La entrada es de esta etiqueta? (la comprobacion del vertice, sin leer la textura todavia) */
bool orgBrickCoincide(uint entrada, uint etiqueta) {
    return (entrada >> BRICK_BITS_SLOT) == etiqueta;
}

/** El slot del atlas que lleva una entrada de la tabla. (o_-) */
int orgBrickSlot(uint entrada) {
    return int(entrada & BRICK_MASCARA_SLOT);
}

/**
 * LA CONSULTA COMPLETA: clave -> entrada -> texel -> una palabra -> (etiqueta casa?) -> slot.
 *
 * <p>Una lectura de textura y tres operaciones. El sampler va por PARAMETRO a proposito: asi el include
 * no necesita un `layout(binding = ...)` y compila hoy, antes de que exista el descriptor. Si el binding
 * viviera aqui, el fichero no compilaria hasta encender el paso y un error de GLSL no apareceria hasta
 * la corrida. ESPEJO de `BrickPool.obtener`.</p>
 *
 * <p>OJO: va AL FINAL porque GLSL exige DECLARACION ANTES DE USO. Cuando vivia arriba llamaba a
 * `orgBrickEntrada`/`orgBrickEtiqueta`/`orgBrickCoincide` sin que existieran todavia y el compilador
 * tiraba SIETE errores en cascada. Lo cazo `terrainShadersCompileToSpirv`, no una corrida.</p>
 */
uint orgBrickLeer(usampler2D tabla, uint clave) {
    uint e = texelFetch(tabla, orgBrickTexel(orgBrickEntrada(clave)), 0).r;
    return orgBrickCoincide(e, orgBrickEtiqueta(clave)) ? uint(orgBrickSlot(e)) : BRICK_NO_HAY;
}
