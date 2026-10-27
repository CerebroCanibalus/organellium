// [DELTA] P3-fix (2026-10-20): LA MASCARA DE TILES VALIDOS (un bit por slot del anillo del near tier).
//
// QUE ES: el atlas del near tier es un ANILLO por seccion de MUNDO. Eso hace que mover la caja no
// invalide lo horneado, pero tambien significa que el tile de un slot lo HEREDA la seccion que entra
// en la caja (con la luz que tenia antes, de otro sitio) y que las secciones que todavia no se han
// horneado tienen lo que hubiera en la imagen (basura).
//
// POR QUE HACE FALTA: el NEAR TIER no le importa (solo mira los tiles de cerca, que estan horneados),
// pero el FAR TIER lee TODO el atlas (2048 celdas x 64 muestras) y el COMPOSITO copia los 256 tiles
// => sin esta mascara, la basura del atlas se transportaba por todo el volumen: el "velo gris
// fluctuante" en la noche y las cuevas que no estaban oscuras.
//
// EL BINDING: lo define quien incluye esto (cada pipeline tiene su numero) =>
//   #define ORG_MASK_BINDING 8   (el far tier)
//   #define ORG_MASK_BINDING 6   (el composito)
#ifndef ORG_MASK_BINDING
#define ORG_MASK_BINDING 8
#endif

layout (std430, binding = ORG_MASK_BINDING) readonly buffer BakedMask {
    uint mask[];
};

/** El tile de este slot del anillo tiene dato valido (esta horneado y su contenido es el de ahora). */
bool tileValido(int slot) {
    if (slot < 0 || slot >= 256) {
        return false;
    }
    return (mask[slot >> 5] & (1u << uint(slot & 31))) != 0u;
}
