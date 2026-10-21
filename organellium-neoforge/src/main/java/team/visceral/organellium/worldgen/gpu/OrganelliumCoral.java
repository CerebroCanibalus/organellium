// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import java.util.ArrayList;
import java.util.List;

/**
 * [DELTA] EL CORAL: la sesion que cose las tres capas (esqueleto -> medula -> [corona]).
 *
 * <p>QUE ES: el coral es el fill en la GPU. Su esqueleto son los <b>lattices</b> (las esquinas
 * del campo, una por filler), que el {@link OrganelliumGpuRegionProducer} ya produce por region
 * (una llamada de kernel, en background). Su medula es el campo por bloque
 * ({@link OrganelliumGpuMedula}), que solo <b>interpola</b> el lattice (no evalua ruido: eso ya
 * esta pagado una vez por region).
 *
 * <p>LA REGLA DE ORO: <b>la CPU NUNCA ESPERA A LA GPU</b>. Si el esqueleto de la celda no esta
 * listo, el coral <b>pide</b> la region (fire-and-forget) y devuelve {@code null}: el chunk se
 * genera por la CPU (el camino de siempre) y la celda se servira en la siguiente ola. Eso es lo
 * que mataba el camino GPU viejo (10x mas lento que la CPU: el worker pagaba la espera en la
 * ruta critica).
 *
 * <p>LA GEOMETRIA: la celda ES la region del lattice (4x4 chunks = 64x64 bloques), asi que el
 * lattice cubre la celda EXACTA y las esquinas del borde son las mismas que las de la celda
 * vecina => la interpolacion es continua entre celdas => <b>sin costuras</b> (y sin halo).
 */
public final class OrganelliumCoral {

    private OrganelliumCoral() {
    }

    /**
     * [DELTA] La geometria de una celda (una region del lattice).
     *
     * @param startX  el primer bloque en X de la region
     * @param startZ  el primer bloque en Z de la region
     * @param minYCell la primera celda vertical (en unidades de celda)
     * @param cellW   bloques por celda en horizontal (4)
     * @param cellH   bloques por celda en vertical (8)
     * @param cellCountY celdas verticales del chunk (48 en el overworld)
     */
    public record Cell(int startX, int startZ, int minYCell, int cellW, int cellH, int cellCountY) {

        /** Bloques por lado de la celda (4 chunks x 16). */
        public static final int CHUNKS_PER_CELL = OrganelliumGpuRegionProducer.REGION_AXIS;
        public static final int BLOCKS_PER_CHUNK = 16;

        public int blocksX() {
            return CHUNKS_PER_CELL * BLOCKS_PER_CHUNK;
        }

        public int blocksZ() {
            return CHUNKS_PER_CELL * BLOCKS_PER_CHUNK;
        }

        public int blocksY() {
            return cellCountY * cellH;
        }

        /** El lattice por filler: celdas + 1 por eje (la esquina que necesita la interpolacion). */
        public int nx() {
            return blocksX() / cellW + 1;
        }

        public int nz() {
            return blocksZ() / cellW + 1;
        }

        public int ny() {
            return cellCountY + 1;
        }

        public int latSize() {
            return nx() * ny() * nz();
        }

        public int nBlocks() {
            return blocksX() * blocksY() * blocksZ();
        }

        /** Los parametros del lattice para el modo "slots" del compilador. */
        public OrganelliumDfClCompiler.SlotParams slotParams() {
            return new OrganelliumDfClCompiler.SlotParams(
                    startX, minYCell * cellH, startZ,
                    cellW, cellH, nx(), ny(), nz(), latSize(),
                    blocksX(), blocksY(), blocksZ());
        }
    }

    /**
     * [DELTA] La sesion del coral: el arbol real compilado en modo slots + un arbol por filler
     * (los que el productor sabe servir) + la sesion de la medula.
     */
    public static final class Session {

        private final Cell cell;
        private final OrganelliumDfClCompiler.Compiled tree;
        private final List<OrganelliumDfClCompiler.Compiled> fillerTrees = new ArrayList<>();
        private final OrganelliumGpuMedula.Session medula;
        /** El esqueleto: fillerCount lattices de latSize valores, followedos (sin copiar). */
        private final double[] packed;

        public Session(Cell cell, OrganelliumDfClCompiler.Compiled tree) {
            this.cell = cell;
            this.tree = tree;
            for (var filler : tree.fillerOrder) {
                // Un arbol por filler (el que el productor sabe servir). OJO: el productor
                // cachea por la IDENTIDAD del Compiled => hay que reusar estos mismos.
                fillerTrees.add(OrganelliumDfClCompiler.compile(filler));
            }
            this.medula = new OrganelliumGpuMedula.Session(tree, cell.slotParams());
            this.packed = new double[fillerTrees.size() * cell.latSize()];
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU")
                    .info("[W-GPU coral] sesion: fillers={} latSize={} bloques={}",
                            fillerTrees.size(), cell.latSize(), cell.nBlocks());
        }

        public int fillerCount() {
            return fillerTrees.size();
        }

        public OrganelliumDfClCompiler.Compiled tree() {
            return tree;
        }

        public Cell cell() {
            return cell;
        }

        /**
         * [DELTA] La medula de la celda, o {@code null} si el esqueleto todavia no esta.
         *
         * <p>Si falta un lattice: se PIDE (fire-and-forget) y se devuelve null => la CPU hace
         * ese chunk por el camino de siempre y la celda se sirve en la siguiente ola. El coral
         * <b>nunca</b> bloquea a la CPU (fue el fallo del camino GPU viejo: 10x mas lento).
         */
        public double[] medula() {
            for (int f = 0; f < fillerTrees.size(); f++) {
                boolean ok = OrganelliumGpuRegionProducer.serveLattice(
                        fillerTrees.get(f), packed, cell.latSize(),
                        cell.startX(), cell.startZ(), cell.minYCell(),
                        cell.cellH(), cell.cellW());
                if (!ok) {
                    OrganelliumGpuRegionProducer.request(fillerTrees.get(f),
                            cell.startX(), cell.startZ(),
                            cell.cellW(), cell.cellH(), cell.minYCell(), cell.cellCountY());
                    return null;
                }
            }
            return medula.upsample(packed, fillerTrees.size(), cell.latSize(), cell.nBlocks());
        }
    }
}
