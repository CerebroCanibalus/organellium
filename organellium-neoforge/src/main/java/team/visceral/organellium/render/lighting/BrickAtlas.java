// [DELTA] (2026-11-15) - Module: neoforge
//
// EL ATLAS DE BRICKS: DONDE VIVE LA LUZ DE LUMINA DISPERSA (paso C2).
//
// QUE ES: una textura `4096 x 512` `R8G8B8A8_UINT` (8 MB) con 4096 bricks de `8x8x8` muestras. Cada
// brick ocupa un tile de `64 x 8` texeles: `64` de ancho (`lx + 8*lz`) y `8` de alto (`ly`). Una seccion
// de 16 bloques son 2x2x2 = 8 bricks.
//
// POR QUE EL TILE ES 64x8 Y NO 8x8x8 APILADO: `texelFetch`/`imageLoad` de una imagen 2D necesita una
// coordenada de DOS componentes; aplanar el eje Y en filas (8 filas) y los otros dos en columnas
// (`lx + 8*lz`, 64 columnas) deja el decode en dos mascaras y un desplazamiento, sin divisiones. La
// alternativa (3D) obliga a una imagen 3D y a un `texelFetch` con ivec3, que este backend ya usa para
// nada y complicaria el atlas del resto.
//
// ESTE FICHERO ES EL ESPEJO DE `organellium_brick_atlas.glsl`. La puerta `BrickAtlasTest` compara las
// constantes y la formula, porque aqui un `8` que deberia ser `64` no da error: escribe la luz de una
// seccion en el brick de otra (la familia de la landmine 111, y con 8 MB de atlas el sintoma es "la luz
// aparece en otro sitio", que se diagnostica como un bug de muestreo).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

/**
 * [DELTA] (2026-11-15) Geometria del atlas de bricks (8^3 por brick, tiles de 64x8).
 *
 * <p>Aritmetica pura: la imagen y el compute necesitan la GPU, pero el MAPEO no, y es donde se rompe en
 * silencio.</p>
 */
public final class BrickAtlas {

    /** Lado de un brick, en muestras (1 muestra por bloque). */
    public static final int LADO = 8;
    /** Muestras de un brick: 8^3 = 512. */
    public static final int MUESTRAS = LADO * LADO * LADO;
    /** Ancho del tile de un brick: `lx + 8*lz` (64 columnas). */
    public static final int TILE_W = LADO * LADO;
    /** Alto del tile de un brick: `ly` (8 filas). */
    public static final int TILE_H = LADO;
    /** Bits de `lz` dentro del indice local: `lx + 8*lz + 64*ly`. */
    public static final int LOG_LADO = 3;
    /** Mascara de `lx + 8*lz` (63). */
    public static final int MASC_COL = TILE_W - 1;

    /** Bricks por fila de tiles: 64. */
    public static final int BRICKS_POR_FILA = 64;
    /** Filas de tiles: 64. */
    public static final int FILAS = BrickPool.MAX_SLOTS / BRICKS_POR_FILA;
    public static final int ANCHO = BRICKS_POR_FILA * TILE_W;      // 4096
    public static final int ALTO = FILAS * TILE_H;                 // 512
    /** 8 MB: 4096 x 512 x 4 bytes. */
    public static final int BYTES_POR_TEXEL = 4;
    public static final int BYTES = ANCHO * ALTO * BYTES_POR_TEXEL;

    private BrickAtlas() {
    }

    /**
     * [DELTA] (2026-11-15) EL INDICE LOCAL de una muestra dentro de su brick: `lx + 8*lz + 64*ly`.
     *
     * <p>Este orden lo fija el horneado (landmine 111: el tile de una seccion es `ly * LATTICE + lx` por
     * columna). Aqui no hay LATTICE: el brick es de 8, asi que el `8` del orden es `TILE_W` y NO cambia
     * con la resolucion del campo.</p>
     */
    public static int local(int lx, int ly, int lz) {
        return (lx & 7) | ((lz & 7) << LOG_LADO) | ((ly & 7) << (2 * LOG_LADO));
    }

    /** La x del atlas para un brick y un indice local (0..511). ESPEJO de `orgBrickAtlasTexel`. (o_-) */
    public static int texelX(int slot, int l) {
        return (slot % BRICKS_POR_FILA) * TILE_W + (l & MASC_COL);
    }

    /** La y del atlas para un brick y un indice local (0..511). ESPEJO de `orgBrickAtlasTexel`. (o_-) */
    public static int texelY(int slot, int l) {
        return (slot / BRICKS_POR_FILA) * TILE_H + (l >> (2 * LOG_LADO));
    }

    /** La x/y juntas, como la calcula el kernel (una sola expresion, un solo sitio). (o_-) */
    public static int texel(int slot, int l) {
        return texelX(slot, l) | (texelY(slot, l) << 16);
    }

    /**
     * [DELTA] (2026-11-15) EL INDICE DE LA SECCION, que es lo que reparte el kernel: una muestra
     * `s` de 0 a 4095 es `brick * 512 + local`.
     *
     * <p>De aqui sale el octante `(i, j, k)` del brick dentro de su seccion: `i = b & 1`,
     * `j = (b >> 1) & 1`, `k = (b >> 2) & 1`. Si el orden del kernel y este no coinciden, el brick se
     * llena con las muestras de otro octante: la luz sale desplazada media seccion.</p>
     */
    public static int brickDe(int s) {
        return s >> 9;                 // 512 muestras por brick
    }

    /** El indice local de una muestra de seccion (0..511). (o_-) */
    public static int localDe(int s) {
        return s & (MUESTRAS - 1);
    }
}
