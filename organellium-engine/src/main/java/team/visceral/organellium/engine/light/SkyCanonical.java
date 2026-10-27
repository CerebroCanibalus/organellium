// [DELTA] Organellium (2026-10-09) - Module: engine
package team.visceral.organellium.engine.light;

import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue;

/**
 * Luz de cielo CANONICA (desde cero, determinista) - D0 del plan LUX
 * (ADR 0013): el estado asentado como FUNCION PURA de los datos de bloques,
 * eliminando la dependencia del flood incremental respecto del orden de
 * llegada (el "wobble" diagnosticado a nivel celda: franjas estables-cortas
 * en y=64-79; ver ab-ledger "B0 + re-seed").
 *
 * <p>Semantica replicada 1:1 del extract vanilla 1.21.1:</p>
 * <ul>
 *   <li>{@code ChunkSkyLightSources.findLowestSourceY / isEdgeOccluded}: por
 *       columna, escaneando desde arriba, la primera arista cuya celda INFERIOR
 *       tiene {@code lightBlock != 0} (o cuyas caras ocluyen en vertical) da
 *       {@code lowestSourceY = celda superior}. Celdas {@code y >= lowestSourceY}
 *       son fuentes (15). Sin arista en el rango -> {@link #NO_SOURCE}
 *       (vanilla {@code NEGATIVE_INFINITY}).</li>
 *   <li>{@code SkyLightEngine.propagateLightSources}: las fuentes se escriben a
 *       15 y se encolan con la restriccion vanilla de direcciones (DOWN solo al
 *       piso de la corrida, horizontal solo por debajo del piso de fuentes del
 *       vecino). La restriccion es una optimizacion correcta mientras TODAS las
 *       columnas vecinas tengan piso (los pasos fuente->fuente nunca mejoran):
 *       con un vecino {@link #NO_SOURCE} en la region se encolan tambien las
 *       celdas adyacentes (guard {@code hole}), para no perder el punto fijo.</li>
 *   <li>{@code LightEngine / SkyLightEngine.propagateIncrease}: worklist FIFO,
 *       solo-incremento; nivel nuevo del destino = {@code desde -
 *       max(1, lightBlock(destino))}; se salta si las caras se ocluyen; una
 *       celda escrita se re-encola mientras {@code nivel > 1}.</li>
 * </ul>
 *
 * <p>Confluencia: el operador es monotono y el worklist solo sube niveles: el
 * resultado es el MENOR punto fijo, un valor unico independiente del orden de
 * la cola. Sumado al orden fijo de siembras (x,z ascendente; y ascendente),
 * dos corridas sobre el mismo input son bit-identicas por construccion.</p>
 *
 * <p>Contrato de region (input completo = el punto de la sintesis D): la region
 * debe ser un mundo cerrado: incluye la banda de cielo abierto sobre todo el
 * terreno y una base que ocluya en/bajo {@code minY}; la luz no entra ni sale
 * por los bordes. Para chunks reales, volcar una region con halo de vecinos
 * (D1). Columnas vecinas fuera de la region se tratan como aire sin fuente
 * ({@code NO_SOURCE}), igual que vanilla con {@code emptyChunkSources}.</p>
 *
 * <p>Limite conocido: {@code compute} aloca {@code sx*sy*sz} ints; para
 * regiones completas de pregen (D2) usar procesamiento por trozos o byte[].</p>
 */
public final class SkyCanonical {

    /** vanilla ChunkSkyLightSources.NEGATIVE_INFINITY: la columna no tiene fuentes de cielo. */
    public static final int NO_SOURCE = Integer.MIN_VALUE;

    /** Orden = net.minecraft.core.Direction.values(). */
    public static final int DIR_DOWN = 0;
    public static final int DIR_UP = 1;
    public static final int DIR_NORTH = 2;
    public static final int DIR_SOUTH = 3;
    public static final int DIR_WEST = 4;
    public static final int DIR_EAST = 5;

    private static final int[] DIR_DX = {0, 0, 0, 0, -1, 1};
    private static final int[] DIR_DY = {-1, 1, 0, 0, 0, 0};
    private static final int[] DIR_DZ = {0, 0, -1, 1, 0, 0};

    /** Oclusion por caras (vanilla Shapes.faceShapeOccludes entre ambas caras). */
    public interface Occlusion {
        /**
         * @param dir direccion de {@code from} hacia {@code to} (DIR_*);
         *            la cara opuesta de {@code to} es {@code dir} opuesto.
         */
        boolean faceOccludes(int fromX, int fromY, int fromZ,
                int toX, int toY, int toZ, int dir);

        /** Ninguna oclusion por caras (solo lightBlock). */
        Occlusion NONE = (fromX, fromY, fromZ, toX, toY, toZ, dir) -> false;
    }

    private SkyCanonical() {
    }

    /**
     * Piso de fuentes de cielo de la columna, replicando
     * {@code ChunkSkyLightSources.findLowestSourceY}: escanea pares
     * (upper, upper-1) desde el tope; la primera arista ocluida devuelve
     * {@code upper}. Sobre el tope de la region hay aire por contrato (la
     * region incluye cielo abierto), asi que la arista virtual (maxY+1, maxY)
     * solo puede ocluirse por {@code lightBlock(maxY) != 0} (aire sin cara de
     * oclusion).
     *
     * @return el Y de la celda superior de la primera arista ocluida, o
     *         {@link #NO_SOURCE} si ninguna arista ocluye hasta {@code minY}.
     */
    public static int lowestSourceY(LightLevels levels, Occlusion occlusion,
            int x, int z, int minY, int maxY) {
        if (levels.lightBlock(x, maxY, z) != 0) {
            return maxY + 1;
        }
        for (int upper = maxY; upper > minY; upper--) {
            int lower = upper - 1;
            if (levels.lightBlock(x, lower, z) != 0
                    || occlusion.faceOccludes(x, upper, z, x, lower, z, DIR_DOWN)) {
                return upper;
            }
        }
        return NO_SOURCE;
    }

    /** Compute con escaneo interno de {@code lowestSourceY} por columna. */
    public static void compute(LightLevels levels, Occlusion occlusion,
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        compute(levels, occlusion, null, minX, minY, minZ, maxX, maxY, maxZ);
    }

    /**
     * Recomputa canonicamente toda la region desde cero (from-scratch) y la
     * escribe a traves de {@link LightLevels#setSky} (pisa basura previa).
     *
     * @param lowestSourceY pisos de fuentes por columna, fila-major sobre
     *        {@code (x-minX) + (z-minZ) * sx}; valores vanilla (Y real o
     *        {@link #NO_SOURCE}). {@code null} = escanear internamente.
     *        D1 debe pasar los de {@code chunk.getSkyLightSources()} (la
     *        altura de vanilla = verdad de codigo, ademas mas rapido).
     */
    public static void compute(LightLevels levels, Occlusion occlusion, int[] lowestSourceY,
            int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        final int sx = maxX - minX + 1;
        final int sy = maxY - minY + 1;
        final int sz = maxZ - minZ + 1;
        final int plane = sx * sz;

        int[] lowest = lowestSourceY;
        if (lowest == null) {
            lowest = new int[plane];
            for (int cz = 0; cz < sz; cz++) {
                for (int cx = 0; cx < sx; cx++) {
                    lowest[cx + cz * sx] = lowestSourceY(levels, occlusion,
                            minX + cx, minZ + cz, minY, maxY);
                }
            }
        }

        int[] level = new int[sx * sy * sz];
        IntArrayFIFOQueue queue = new IntArrayFIFOQueue();

        // Siembras: fuentes en 15 + encolado con la restriccion vanilla
        // (y == piso -> DOWN; y < piso del vecino -> horizontal). La cola es
        // FIFO con orden de insercion fijo (cz, cx, y) = determinismo.
        for (int cz = 0; cz < sz; cz++) {
            for (int cx = 0; cx < sx; cx++) {
                int floor = lowest[cx + cz * sx];
                if (floor == NO_SOURCE) {
                    continue;
                }
                int start = Math.max(floor, minY);
                if (start > maxY) {
                    continue;
                }
                int north = floorAt(lowest, sx, sz, cx, cz - 1);
                int south = floorAt(lowest, sx, sz, cx, cz + 1);
                int west = floorAt(lowest, sx, sz, cx - 1, cz);
                int east = floorAt(lowest, sx, sz, cx + 1, cz);
                // Vecino SIN fuente dentro de la region (columna agujero): la
                // restriccion vanilla "y < pisoVecino" asume que toda columna
                // tiene piso (en vanilla NO_SOURCE = chunk ausente, que ni
                // almacena luz). Con agujero, esa regla solo encolaria el piso y
                // la luz lateral entraria decaiendo -1/step: NO alcanzaria el
                // punto fijo. Las celdas de la columna adyacente al agujero se
                // encolan en TODAS sus y (la fila completa es la "puerta" del
                // agujero); el costo es solo en columnas agujero/perimetro.
                boolean hole = (cz > 0 && lowest[cx + (cz - 1) * sx] == NO_SOURCE)
                        || (cz < sz - 1 && lowest[cx + (cz + 1) * sx] == NO_SOURCE)
                        || (cx > 0 && lowest[(cx - 1) + cz * sx] == NO_SOURCE)
                        || (cx < sx - 1 && lowest[(cx + 1) + cz * sx] == NO_SOURCE);
                for (int y = start; y <= maxY; y++) {
                    int idx = (y - minY) * plane + cz * sx + cx;
                    level[idx] = 15;
                    if (y == floor || hole
                            || y < north || y < south || y < west || y < east) {
                        queue.enqueue(idx);
                    }
                }
            }
        }

        // Flood FIFO solo-incremento (propagateIncrease; sin la omision de
        // direccion de vanilla: el backtrack nunca mejora, y menos aristas de
        // encolado = mismo punto fijo).
        while (!queue.isEmpty()) {
            int idx = queue.dequeueInt();
            int lvl = level[idx];
            if (lvl <= 1) {
                continue;
            }
            int cy = idx / plane;
            int rem = idx - cy * plane;
            int cz = rem / sx;
            int cx = rem - cz * sx;
            int wx = minX + cx;
            int wy = minY + cy;
            int wz = minZ + cz;
            for (int dir = 0; dir < 6; dir++) {
                int nx = cx + DIR_DX[dir];
                int ny = cy + DIR_DY[dir];
                int nz = cz + DIR_DZ[dir];
                if (nx < 0 || nx >= sx || ny < 0 || ny >= sy || nz < 0 || nz >= sz) {
                    continue;
                }
                int nidx = ny * plane + nz * sx + nx;
                int cur = level[nidx];
                int to = lvl - Math.max(1, levels.lightBlock(minX + nx, minY + ny, minZ + nz));
                if (to <= cur) {
                    continue;
                }
                if (occlusion.faceOccludes(wx, wy, wz,
                        minX + nx, minY + ny, minZ + nz, dir)) {
                    continue;
                }
                level[nidx] = to;
                if (to > 1) {
                    queue.enqueue(nidx);
                }
            }
        }

        for (int cy = 0; cy < sy; cy++) {
            for (int cz = 0; cz < sz; cz++) {
                int row = cy * plane + cz * sx;
                for (int cx = 0; cx < sx; cx++) {
                    levels.setSky(minX + cx, minY + cy, minZ + cz, level[row + cx]);
                }
            }
        }
    }

    private static int floorAt(int[] lowest, int sx, int sz, int cx, int cz) {
        if (cx < 0 || cx >= sx || cz < 0 || cz >= sz) {
            return NO_SOURCE;
        }
        return lowest[cx + cz * sx];
    }
}
