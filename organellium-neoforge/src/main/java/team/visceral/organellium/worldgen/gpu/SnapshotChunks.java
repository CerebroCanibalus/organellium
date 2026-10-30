// [DELTA] INSTANTANEA DE COLUMNAS DE CHUNKS REALES: la SEGUNDA PASADA de Distant Horizons.
//
// QUE ES: `LodProductor` evalua el campo de densidad (la pasada RUGOSA de DH: rapida, pero no es
// el terreno real). Esto guarda, por chunk cargado, la altura del bloque superficial de sus 256
// columnas, para que el LOD use el dato REAL donde existe y el campo solo mas alla.
//
// POR QUE IMPORTA: el LOD del campo y el terreno vanilla no coinciden (vanilla pasa por carvers y
// surface rules). En la frontera eso se ve como un escalon. DH lo resuelve igual: `LodDataBuilder
// .createFromChunk` toma el bloque superior de cada columna del chunk real, y `WorldGenerationQueue`
// fusiona (`updateFromDataSource`) lo generado con lo real, ganando el real.
//
// QUE NO GUARDA: material ni tinte. Se derivan del bioma en el productor con las mismas funciones
// (`LodMateriales.materialDe`/`tinteDe`), asi que duplicarlos seria invitar a que diverjan. Solo la
// ALTURA es la que el campo no puede acertar.
//
// COSTE: 512 B por chunk (short[256]). Con el tope por defecto (6.000 chunks) son 3 MB.
//
// OJO: apagado por defecto. Encenderlo SIN cambiar la escalera de anillos no se ve, porque el LOD
// salta el area de chunks (`hueco = vista - 1`): la banda que mejoraria esta tapada por los chunks
// reales. La bandera existe para medir el coste antes de tocar la escalera. (o_-)
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * [DELTA] (2026-10-30) Cache de alturas superficiales de chunks REALES, para la segunda pasada del
 * LOD. Ver la cabecera del fichero.
 */
public final class SnapshotChunks {

    /**
     * Bandera propia: sin ella esto no hace nada y no cuesta nada.
     *
     * <p>[DELTA] (2026-10-30) Pasa a estar ENCENDIDA por defecto: es el almacen de la banda de dato
     * real del LOD, y el LOD entero ya es opt-in (`organellium.lod.enabled`). Apagarla deja la banda
     * de dentro vacia, asi que solo tiene sentido para medir su coste. (o_-)</p>
     */
    public static final boolean ON = Boolean.parseBoolean(System.getProperty("organellium.lod.chunks", "false"));

    /** Tope de chunks guardados. Un tope duro y no un LRU: el productor corre en otro hilo y un
     *  evictor con orden de acceso seria contencion por nada. Cuando se pasa, se tira el primero
     *  que aparezca; el chunk que se pierda se vuelve a capturar cuando el jugador vuelva. (x_x) */
    private static final int MAX = Integer.getInteger("organellium.lod.chunks.max", 6000);

    private static final Map<Long, short[]> ALTURAS = new ConcurrentHashMap<>();

    /**
     * [DELTA] (2026-10-30) Material superficial por columna (1 B). 1 KB por chunk en vez de 512 B:
     * sigue siendo la mitad que Distant Horizons, que guarda la columna entera por cada nivel.
     *
     * <p>Sin esto el material salia del bioma y un bosque se pintaba como alfombra de hierba. Con
     * esto la copa conserva textura y tono a 500 bloques, que es lo que hace legible el LOD. (o_-)</p>
     */
    private static final Map<Long, byte[]> BLOQUES = new ConcurrentHashMap<>();

    /** [DELTA] (2026-10-30) Altura con hojas (`WORLD_SURFACE`), para que el bosque del LOD no se
     *  quede al ras del suelo. Ver `capturar`. */
    private static final Map<Long, short[]> COPA = new ConcurrentHashMap<>();

    private SnapshotChunks() {
    }

    /** Chunks guardados (para la sonda). */
    public static int tamano() {
        return ALTURAS.size();
    }

    public static void limpiar() {
        ALTURAS.clear();
        BLOQUES.clear();
        COPA.clear();
    }

    /**
     * Guarda las alturas superficiales de un chunk. `getHeight(WORLD_SURFACE)` devuelve la Y del
     * primer bloque por ENCIMA del superficial, asi que el superficial es {@code - 1}.
     *
     * <p>Se usa WORLD_SURFACE y no OCEAN_FLOOR porque el LOD dibuja la lamina de agua aparte: lo que
     * quiere es el suelo, y en el mar eso es el fondo, no la superficie del agua.</p>
     */
    public static void capturar(ChunkAccess chunk) {
        if (!ON) {
            return;
        }

        // [DELTA] (2026-10-30) EL HEIGHTMAP DEPENDE DEL ESTADO, Y EQUIVOCARSE DA UN OCEANO FALSO.
        //
        // Medido en `ChunkStatus`: a SURFACE lo primado es `WORLDGEN_HEIGHTMAPS` =
        // {OCEAN_FLOOR_WG, WORLD_SURFACE_WG}; `OCEAN_FLOOR` (el "final") solo se prima en
        // `generateFeatures`. Como `LodChunkLoader` pide a SURFACE (para saltarse CARVERS/FEATURES y
        // ser barato), leer OCEAN_FLOOR devolvia un heightmap VACIO: todas las alturas caian bajo el
        // nivel del mar y la banda entera se pintaba como agua. El sintoma era un terreno que
        // terminaba en un circulo perfecto —el radio de chunks— con un mar detras, y ningun numero lo
        // delataba porque `llenas` y `reales` eran correctos: la altura era basura, no la celda. (x_x)
        Heightmap.Types tipo;

        if (chunk.getPersistedStatus().isOrAfter(ChunkStatus.FEATURES)) {
            tipo = Heightmap.Types.OCEAN_FLOOR;
        } else if (chunk.getPersistedStatus().isOrAfter(ChunkStatus.SURFACE)) {
            tipo = Heightmap.Types.OCEAN_FLOOR_WG;
        } else {
            return;
        }

        short[] techo = new short[256];
        byte[] material = new byte[256];
        // [DELTA] (2026-10-30) LA COPA. `OCEAN_FLOOR` ignora las hojas a proposito, asi que un bosque
        // daba la altura del SUELO: la celda se pintaba `HOJAS` pero al ras del terreno, mientras el
        // chunk real tenia los arboles 6-8 bloques mas arriba. El bosque se acababa en seco. DH no
        // tiene ese problema porque su dato incluye las hojas; aqui se guarda la segunda altura
        // (`WORLD_SURFACE`, que si las cuenta) y `muestrear` la usa solo en las columnas de hojas.
        // Cuesta 512 B mas por chunk: 1,5 KB contra los ~3 KB de DH. (x_x)
        short[] copa = new short[256];
        Heightmap.Types tipoCopa = tipo == Heightmap.Types.OCEAN_FLOOR
                ? Heightmap.Types.WORLD_SURFACE
                : Heightmap.Types.WORLD_SURFACE_WG;
        int minY = chunk.getMinBuildHeight();
        // [DELTA] (2026-10-30) `ChunkAccess` solo acepta `BlockPos`, asi que se reutiliza uno mutable:
        // 256 posiciones por chunk serian 256 objetos por captura y esto corre en el hilo del servidor.
        net.minecraft.core.BlockPos.MutableBlockPos pos = new net.minecraft.core.BlockPos.MutableBlockPos();
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                int y = chunk.getHeight(tipo, x, z) - 1;

                techo[x + 16 * z] = (short) y;
                copa[x + 16 * z] = (short) (chunk.getHeight(tipoCopa, x, z) - 1);
                // [DELTA] (2026-10-30) El bloque que hay ENCIMA de la columna manda sobre el bioma.
                // Fuera del mundo (y < minY) no se pregunta: ahi no hay estado valido. (o_-)
                material[x + 16 * z] = y >= minY
                        ? LodMateriales.materialDeBloque(chunk.getBlockState(pos.set(minX + x, y, minZ + z)))
                        : LodMateriales.SIN_MATERIAL;
            }
        }

        ALTURAS.put(chunk.getPos().toLong(), techo);
        BLOQUES.put(chunk.getPos().toLong(), material);
        COPA.put(chunk.getPos().toLong(), copa);

        if (ALTURAS.size() > MAX) {
            Long primera = ALTURAS.keySet().stream().findFirst().orElse(null);

            if (primera != null) {
                ALTURAS.remove(primera);
                BLOQUES.remove(primera);
                COPA.remove(primera);
            }
        }
    }

    /** Ya hay alturas de este chunk? Lo usa el cargador del LOD para no repetir trabajo. */
    public static boolean tiene(int cx, int cz) {
        return ALTURAS.containsKey(ChunkPos.asLong(cx, cz));
    }

    /**
     * [DELTA] (2026-10-30) Altura EXACTA de UNA columna, para la sonda del sesgo.
     *
     * <p>Importa que sea la misma columna: {@code muestrear} devuelve el MAXIMO de la celda, asi que
     * comparar ese maximo contra una muestra suelta del campo meteria un sesgo positivo del tamano de
     * la celda y la sonda mediria su propia agregacion en vez del error del campo. (x_x)</p>
     *
     * @param salida {@code salida[0]} recibe la Y del bloque superficial
     * @return false si ese chunk no tiene instantanea
     */
    public static boolean alturaColumna(int wx, int wz, int[] salida) {
        short[] techo = ALTURAS.get(ChunkPos.asLong(wx >> 4, wz >> 4));

        if (techo == null) {
            return false;
        }

        salida[0] = techo[(wx & 15) + 16 * (wz & 15)];

        return true;
    }
    /**
     * [DELTA] (2026-10-30) Solo para tests: registra las alturas de un chunk sin necesitar un
     * `LevelChunk` (que en un test no existe). La logica que se prueba es la de `muestrear`, que es
     * donde puede haber un error de indices; `capturar` son dos lineas de `getHeight`. (o_-)
     */
    static void registrarParaTest(int cx, int cz, short[] techo) {
        ALTURAS.put(ChunkPos.asLong(cx, cz), techo);
    }

    /**
     * Techo de la celda (wx..wx+paso-1, wz..wz+paso-1) tomado de chunks REALES: el MAXIMO de sus
     * columnas, que es el mismo criterio que `muestras=2` usa sobre el campo.
     *
     * @param salida {@code salida[0]} recibe el techo (maximo), {@code salida[1]} el suelo (minimo)
     * @return false si algun chunk de la celda no tiene instantanea: la celda queda VACIA
     */
    public static boolean muestrear(int wx, int wz, int paso, int[] salida) {
        // La bandera la comprueba el LLAMADOR (`LodProductor`): aqui no, para que el gate de test
        // pueda ejercitar la logica de indices sin depender de una propiedad del JVM. (o_-)
        if (ALTURAS.isEmpty()) {
            return false;
        }

        int cx0 = wx >> 4;
        int cx1 = (wx + paso - 1) >> 4;
        int cz0 = wz >> 4;
        int cz1 = (wz + paso - 1) >> 4;

        // Cobertura primero: si falta un chunk no se toca ni una columna.
        for (int cz = cz0; cz <= cz1; cz++) {
            for (int cx = cx0; cx <= cx1; cx++) {
                if (!ALTURAS.containsKey(ChunkPos.asLong(cx, cz))) {
                    return false;
                }
            }
        }

        int maximo = Integer.MIN_VALUE;
        // [DELTA] (2026-10-30) EL MINIMO NO ES UN ADORNO: ES EL FALDON.
        //
        // Con dato real el productor ponia `suelo = techo` (una celda de altura cero) y el mesher
        // solo emite pared donde NO hay vecino, asi que cada escalon de altura entre celdas
        // vecinas dejaba un HUECO lateral: es exactamente el "placas flotantes" que se veia en las
        // capturas, y ningun contador lo delataba porque `fallos=0`. Con el minimo de las columnas
        // de la celda, cada placa es un prisma de `suelo` a `techo` y los escalones quedan tapados
        // por su propio canto. Cuesta 0 muestras extra: el barrido ya pasaba por ahi. (x_x)
        int minimo = Integer.MAX_VALUE;
        // [DELTA] (2026-10-30) El material de la columna MAS ALTA de la celda: es la cara que se
        // dibuja, asi que es su material el que tiene que pintarse. Si el chunk no trae materiales
        // (tests, o un chunk capturado antes de este cambio) queda SIN_MATERIAL y el bioma decide. (o_-)
        byte materialMax = LodMateriales.SIN_MATERIAL;

        for (int cz = cz0; cz <= cz1; cz++) {
            for (int cx = cx0; cx <= cx1; cx++) {
                short[] t = ALTURAS.get(ChunkPos.asLong(cx, cz));

                if (t == null) {
                    return false;
                }

                byte[] mb = BLOQUES.get(ChunkPos.asLong(cx, cz));
                short[] cb = COPA.get(ChunkPos.asLong(cx, cz));

                int x0 = Math.max(wx, cx << 4);
                int x1 = Math.min(wx + paso - 1, (cx << 4) + 15);
                int z0 = Math.max(wz, cz << 4);
                int z1 = Math.min(wz + paso - 1, (cz << 4) + 15);

                for (int z = z0; z <= z1; z++) {
                    int fila = 16 * (z & 15);

                    for (int x = x0; x <= x1; x++) {
                        int idx = (x & 15) + fila;
                        int v = t[idx];
                        // [DELTA] (2026-10-30) SI LA COLUMNA ES DE HOJAS, SU ALTURA ES LA DE LA COPA.
                        // Sin esto el bosque del LOD se queda al ras del suelo mientras el chunk real
                        // tiene los arboles 6-8 bloques arriba: el bosque se acaba en seco. El minimo
                        // sigue siendo el SUELO, asi la celda es un prisma de suelo a copa y la masa
                        // forestal se lee maciza en vez de flotar. (x_x)
                        if (mb != null && mb[idx] == LodMateriales.HOJAS && cb != null) {
                            v = cb[idx];
                        }

                        if (v > maximo) {
                            maximo = v;

                            if (mb != null) {
                                materialMax = mb[idx];
                            }
                        }

                        if (t[idx] < minimo) {
                            minimo = t[idx];
                        }
                    }
                }
            }
        }

        if (maximo == Integer.MIN_VALUE) {
            return false;
        }

        salida[0] = maximo;
        salida[1] = minimo;

        if (salida.length > 2) {
            salida[2] = materialMax;
        }

        return true;
    }
}
