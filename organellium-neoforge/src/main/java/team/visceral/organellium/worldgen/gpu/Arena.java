// [DELTA] (2026-11-01) - Module: neoforge
//
// LA ARENA DEL LOD, EN SU PROPIO FICHERO.
//
// POR QUE EXISTE: estas constantes vivian en `LodMalla` (el mesher de ALTURAS) y las lee el camino
// NUEVO (`FuenteAlmacen` y `LodRenderer`). Al retirar el mesher viejo se habrian ido con el. Se
// extraen ANTES del borrado.
//
// LA REGLA QUE NO SE PUEDE ROMPER: estos numeros tienen que decir LO MISMO que
// `OPAQUE_ARENA_VERTEX_BYTES` y `OPAQUE_ARENA_INDEX_BYTES` de `CalderaBridge`. Se copian a mano (y no
// se leen de alli) porque esta clase la usan los tests del worldgen sin cliente, y tocar
// `CalderaBridge` desde su inicializacion arrastraria todo su estado estatico. El guardia contra la
// deriva era `LodMallaTest`; al retirarlo, la comparacion queda pendiente de re-anclar. (x_x)
package team.visceral.organellium.worldgen.gpu;

/**
 * El tamano de la arena opaca del LOD. Ver la cabecera del fichero.
 */
public final class Arena {

    /** [DELTA] (2026-11-01) Bytes del vertice INTERNO plano de `EXTERNAL_LOD`: USHORT x4 + UBYTE x4. (o_-) */
    public static final int BYTES_VERTICE_INTERNO = 20;

    /** [DELTA] (2026-11-01) Bytes del vertice INTERNO texturizado (16 del plano + rect + tileUV). (o_-) */
    public static final int BYTES_VERTICE_INTERNO_TEX = 24;

    /**
     * [DELTA] (2026-11-01) 64 MB por defecto: con 16 MB el LOD no podia ni pagar su propio anillo
     * (medido). La MISMA expresion que `CalderaBridge`, para que las dos copias no se separen. (o_-)
     */
    public static final int VERTEX_BYTES =
            Math.max(4, Integer.getInteger("organellium.lod.arena.mb", 64)) * 1024 * 1024;

    /** Indices que caben en la arena de indices (`OPAQUE_ARENA_INDEX_BYTES` / 4). */
    public static final int INDICES = VERTEX_BYTES / 2 / 4;

    /** Vertices PLANOS que caben en la arena opaca. */
    public static final int VERTICES = VERTEX_BYTES / BYTES_VERTICE_INTERNO;

    /** Vertices TEXTURIZADOS que caben en la arena opaca (24 B por vertice interno). */
    public static final int VERTICES_TEX = VERTEX_BYTES / BYTES_VERTICE_INTERNO_TEX;

    private Arena() {
    }
}
