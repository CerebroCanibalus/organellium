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

/**
 * El tile de este slot del anillo tiene dato valido (esta horneado y su contenido es el de ahora).
 *
 * <p>[DELTA] S5-L128-fix (2026-11-23) **EL LIMITE ESTABA CABLEADO A 256 Y LA CAJA TIENE 8000.**</p>
 *
 * <p>Este `256` es de cuando el atlas era de 256 tiles. Con BOX=20 hay `SLOTS` = 8000, asi que
 * `tileValido` respondia FALSE para 7744 de las 8000 secciones y los dos consumidores se apagaban en
 * silencio: el COMPOSITO (`field_splat`) copiaba `baked = 0` y escribia CERO sobre el campo, y la GI
 * (`field_gi`) leia el mismo cero. El sintoma fue exactamente el reporte del 23-11: "la luz es pura
 * vanilla, sin color", porque el terreno lee el COMPOSITO y lo encontraba a cero (el atlas HORNEADO
 * seguia bien: por eso la sonda leia el naranja de la antorcha). No daba un solo error.</p>
 *
 * <p>El limite sale de `SLOTS` (`organellium_atlas.glsl`), que este include EXIGE en alcance: los dos
 * consumidores incluyen el atlas antes que esto. (o_O)</p>
 */
bool tileValido(int slot) {
    if (slot < 0 || slot >= int(SLOTS)) {
        return false;
    }
    return (mask[slot >> 5] & (1u << uint(slot & 31))) != 0u;
}
