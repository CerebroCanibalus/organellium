// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import team.visceral.organellium.worldgen.Sondas;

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

        /**
         * Bloques por lado de la celda = chunks por lado x 16.
         *
         * <p>[DELTA] (2026-10-26) B2: sigue a {@code CorazonCeldas.LADO} (la definicion de la
         * celda), NO a {@code REGION_AXIS} (la region del productor de lattice). Con LADO=4 los
         * dos valen 4 y esto es identico; con LADO=8 la celda pide 128 bloques (33 puntos por
         * eje) y el productor ya sabe coser las 2x2 regiones (`requestAll`/`servir`).
         */
        public static final int CHUNKS_PER_CELL =
                team.visceral.organellium.worldgen.corazon.CorazonCeldas.LADO;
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
    /** [DELTA] Sonda: cuantos avisos de 'filler sin lattice' se han escrito (throttle). */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_MEDULA =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Sonda de reticula: cuantas celdas registran su esquina compartida. */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_RETICULA =
            new java.util.concurrent.atomic.AtomicInteger();

    /** [DELTA] (2026-10-26) Sonda de la reticula del TECHO (j=47/j=48) en la celda del muro. */
    private static final java.util.concurrent.atomic.AtomicInteger SONDA_LATIZ =
            new java.util.concurrent.atomic.AtomicInteger();

    public static final class Session {

        private final Cell cell;
        private final OrganelliumDfClCompiler.Compiled tree;
        private final List<OrganelliumDfClCompiler.Compiled> fillerTrees = new ArrayList<>();
        private final OrganelliumGpuMedula.Session medula;
        /** El esqueleto: fillerCount lattices de latSize valores, seguidos (en float: REGLA). */
        private final float[] packed;
        /** El lattice del productor (double[]): se sirve ahi y se pasa a float. */
        private final double[] scratch;

        public Session(Cell cell, OrganelliumDfClCompiler.Compiled tree) {
            this.cell = cell;
            this.tree = tree;
            for (var filler : tree.fillerOrder) {
                // Un arbol por filler (el que el productor sabe servir). OJO: el productor
                // cachea por la IDENTIDAD del Compiled => hay que reusar estos mismos.
                // Y se compilan en FP32 (REGLA: el coral es GPU f32 => el esqueleto tambien:
                // el lattice tiene precision de float, no solo el bloque).
                fillerTrees.add(OrganelliumDfClCompiler.compile(filler, null, true));
            }
            this.medula = OrganelliumGpuMedula.compartida(tree, cell.slotParams());
            // [DELTA] (2026-10-26) VOLCADO DEL FUENTE CL DEL JUEGO, para compararlo con el del test.
            // El test construye el mundo con `NoiseRouterData.bootstrap()` (DATAGEN) y el juego lee
            // el JSON del jar. Medido: programa=22621 chars en el juego y 22651 en el test => SON
            // DISTINTOS, o sea que todos los tests de paridad han validado un arbol que el juego NO
            // usa. Este volcado dice DONDE difieren. (o_O)
            String dumpDfcl = System.getProperty("organellium.dfcl.dump");
            if (dumpDfcl != null && !dumpDfcl.isEmpty()) {
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(dumpDfcl),
                            tree.kernelSource);
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                            "[W-GPU dfcl] fuente del JUEGO volcado a {} ({} chars)",
                            dumpDfcl, tree.kernelSource.length());
                } catch (Throwable t) {
                    org.slf4j.LoggerFactory.getLogger("Organellium-GPU").warn(
                            "[W-GPU dfcl] volcado fallo: {}", t.toString());
                }
            }
            this.packed = new float[fillerTrees.size() * cell.latSize()];
            this.scratch = new double[cell.latSize()];
            org.slf4j.LoggerFactory.getLogger("Organellium-GPU")
                    .info("[W-GPU coral] sesion: fillers={} latSize={} bloques={}",
                            fillerTrees.size(), cell.latSize(), cell.nBlocks());
        }

        /**
         * [DELTA] (2026-10-21) LA MISMA SESION CON OTRA CELDA: reusa los {@code Compiled} (y sus
         * filler trees) en vez de recompilar.
         *
         * <p>POR QUE: el compilador NO cuece el origen de la celda en el programa (el origen va
         * como argumento del productor), pero el productor cachea por la IDENTIDAD del
         * {@code Compiled} =&gt; una sesion por celda pedia un programa NUEVO por celda (medido:
         * 51 compilaciones en una corrida de 289 chunks y 5 ch/s). Con la plantilla, el mundo
         * entero usa UN programa por filler.
         */
        public Session conCelda(Cell otra) {
            return new Session(otra, this.tree, new ArrayList<>(this.fillerTrees));
        }

        /** [DELTA] Constructor que NO recompila: recibe los arboles ya compilados. */
        public Session(Cell cell, OrganelliumDfClCompiler.Compiled tree,
                       List<OrganelliumDfClCompiler.Compiled> fillers) {
            this.cell = cell;
            this.tree = tree;
            this.fillerTrees.addAll(fillers);
            this.medula = OrganelliumGpuMedula.compartida(tree, cell.slotParams());
            this.packed = new float[fillerTrees.size() * cell.latSize()];
            this.scratch = new double[cell.latSize()];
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
        /**
         * [DELTA] (2026-10-23) CONSULTA PURA: estan los 5 esqueletos? NO copia y NO pide.
         * Es lo que debe llamar `tiene()` del latido; `medula()` es el ENSAMBLADO (una vez).
         */
        /**
         * [DELTA] (2026-10-26, ADR 0017) LATTICE EN LINEA (`organellium.coral.lattice.linea`).
         * Default OFF hasta que su puerta (`LatticeParidadTest` + una corrida con `porCpu`) de
         * verde: calcular en el hilo que pide es lo que convierte "pedido en curso -> vanilla" en
         * "el chunk sale del coral". Con el OFF queda la espera acotada de abajo.
         */
        /**
         * [DELTA] (2026-10-26, ADR 0017) LATTICE EN LINEA. **DEFAULT ON desde el 2026-10-26**: salio
         * verde su puerta funcional (`run18`: 637 chunks servidos, `cuadroNulo=0`, los 38 de CPU
         * fueron solo `barba`) y es lo que convierte "pedido en curso -> vanilla" en "el chunk sale
         * del coral". `LatticeParidadTest.lineaCalculaSinEsperarAlPool` cubre el calculo.
         */
        private static final boolean LATTICE_LINEA = !"false".equalsIgnoreCase(
                System.getProperty("organellium.coral.lattice.linea", "true"));

        /**
         * [DELTA] (2026-10-26, ADR 0017) Cuanto se espera el lattice de la celda antes de rendirse.
         * Default 50 ms; 0 lo apaga (comportamiento anterior: "pedido en curso" => chunk a vanilla).
         */
        private static final long ESPERA_LATTICE_NS = Math.max(0L,
                Long.getLong("organellium.coral.lattice.espera.ms", 50L)) * 1_000_000L;

        /**
         * [DELTA] (2026-10-26) Ventana de ESPERA ACTIVA antes de tocar el reloj del SO. El lattice
         * llega en ~1-3 ms cuando se calcula en linea, asi que girar aqui es mas barato que un
         * `sleep` (que en Windows cuesta 15,6 ms por vuelta). (o_O)
         */
        private static final long SPIN_LATTICE_NS = Math.max(0L,
                Long.getLong("organellium.coral.lattice.spin.ms", 4L)) * 1_000_000L;

        /** [DELTA] (2026-10-26) Guarda de reentrada: la espera re-llama a `empaquetarEsqueleto`. */
        private static final ThreadLocal<Boolean> REINTENTANDO_LATTICE =
                ThreadLocal.withInitial(() -> Boolean.FALSE);

        public boolean esqueletoListo() {            for (int f = 0; f < fillerTrees.size(); f++) {
                if (!OrganelliumGpuRegionProducer.tieneCelda(fillerTrees.get(f),
                        cell.nx(), cell.ny(), cell.nz(),
                        cell.startX(), cell.startZ(), cell.minYCell(), cell.cellH(),
                        cell.cellW())) {
                    return false;
                }
            }
            return true;
        }

        public float[] medula() {
            if (!empaquetarEsqueleto()) {
                return null;
            }
            // El ORIGEN va como argumento: la sesion de la medula es COMPARTIDA por arbol.
            return medula.upsample(packed, fillerTrees.size(), cell.latSize(), cell.nBlocks(),
                    cell.slotParams());
        }

        /**
         * [DELTA] (2026-10-23) LA MEDULA SIN READBACK: deja el campo en la VRAM y devuelve si lo
         * consiguio (si el esqueleto no esta, lo PIDE y devuelve {@code false}: la CPU no espera).
         *
         * <p>POR QUE: los 6,3 MB del campo se leian a la CPU y se volvian a subir en CADA etapa
         * (corona, monda, rinon) = 30 MB por celda de PCIe que no hacian falta para nada.
         */
        public boolean medulaEnGpu(long bufLat, long bufSalida) {
            // [DELTA] (2026-10-26) PARTIR EL HITO. `medula` del reparto son DOS cosas MUY distintas
            // y se optimizan distinto: (a) `empaquetarEsqueleto` = el LATTICE (5 kernels de arbol,
            // 14.161 puntos cada uno, + su drain, y ademas la espera acotada si no estaba listo);
            // (b) `upsampleEn` = el kernel por bloque (1,57 M work-items) + SU drain. Sin esta
            // particion, "medula=55 ms" no dice cual de las dos manda. Solo con profiling. (•_•)
            long t0 = System.nanoTime();
            if (!empaquetarEsqueleto()) {
                return false;
            }
            long t1 = System.nanoTime();
            this.medula.upsampleEn(bufLat, bufSalida, this.packed, fillerTrees.size(),
                    cell.latSize(), cell.nBlocks(), cell.slotParams());
            long t2 = System.nanoTime();
            if (Boolean.getBoolean("organellium.gpu.profiling")
                    && SONDA_MEDULA_SPLIT.incrementAndGet() <= 60) {
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU coral] medula: esqueleto={} ms upsample={} ms"
                                + " ({} fillers, {} puntos de lattice)",
                        (t1 - t0) / 1_000_000L, (t2 - t1) / 1_000_000L,
                        fillerTrees.size(), cell.latSize());
            }
            return true;
        }

        /** [DELTA] (2026-10-26) Cuantas lineas de la particion de `medula` se emiten. */
        private static final java.util.concurrent.atomic.AtomicInteger SONDA_MEDULA_SPLIT =
                new java.util.concurrent.atomic.AtomicInteger();

        /**
         * [DELTA] (2026-10-23) EL ESQUELETO A {@code packed}. Devuelve {@code false} si falta
         * algun filler (y entonces los PIDE todos, sin bloquear).
         */
        public boolean empaquetarEsqueleto() {
            // [DELTA] (2026-10-22) S3-a: SE PIDEN TODOS LOS FILLERS QUE FALTEN, NO SOLO EL PRIMERO.
            // POR QUE (medido): el bucle viejo hacia `request(...)` del PRIMER filler ausente y
            // `return null`. Con 5 fillers por celda eso son CINCO RONDAS de pedido antes de poder
            // servir un solo chunk, y el pregen entero dura ~6,6 s => medido `preg/celda=12
            // serv/celda=1`, `sin_lattice=341` con `drops=0 y vivas=131` (no era saturacion: era
            // que faltaba pedir).
            boolean falta = false;
            java.util.List<OrganelliumDfClCompiler.Compiled> faltan =
                    new java.util.ArrayList<>(fillerTrees.size());
            for (int f = 0; f < fillerTrees.size(); f++) {
                // [DELTA] (2026-10-26) COSIDO: con una celda mayor que una region (B2: LADO=8) hay
                // que servir las 2x2 y coserlas. `serveLattice` (una region) devolvia false para
                // siempre y el coral quedaba mudo (`producidas=0`, medido en `lado8`).
                boolean ok = OrganelliumGpuRegionProducer.servir(
                        fillerTrees.get(f), scratch,
                        cell.nx(), cell.ny(), cell.nz(),
                        cell.startX(), cell.startZ(), cell.minYCell(),
                        cell.cellH(), cell.cellW());
                if (!ok) {
                    // [DELTA] SONDA: que filler y que region se piden (el bloqueo del coral).
                    // [DELTA] (2026-10-29) `Sondas.ON` DELANTE del atomico: con la bandera apagada (el caso del
        // jugador) C2 pliega el `static final` y borra la rama Y el incremento. Sin este gate el
        // coste era permanente en generacion por un volcado de desarrollo. (o_-)
        if (Sondas.ON && SONDA_MEDULA.incrementAndGet() <= 20) {
                        org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                                "[W-GPU coral] medula: filler {} sin lattice (region {},{} "
                                        + "cellW={} cellH={} latSize={})", f, cell.startX(),
                                cell.startZ(), cell.cellW(), cell.cellH(), cell.latSize());
                    }
                    faltan.add(fillerTrees.get(f));
                    falta = true;
                    continue;
                }
                // REGLA: el coral es fp32 => el lattice pasa a float (los valores ya son de
                // precision float: los fillers se compilan en fp32).
                for (int i = 0; i < cell.latSize(); i++) {
                    packed[f * cell.latSize() + i] = (float) scratch[i];
                }
            }
            if (!faltan.isEmpty()) {
                // [DELTA] (2026-10-22) S1: la celda entra al productor como UNA unidad (los 5
                // fillers comparten coordenadas) => sus lattices llegan juntos y no escalonados.
                // [DELTA] (2026-10-26, ADR 0017) LATTICE EN LINEA vs POOL. Con `linea` encendido el
                // hilo que pide CALCULA la region (mismos Pedido/procesarOndaInterno que el pool,
                // sin duplicar geometria), asi que al volver de aqui el lattice YA esta. El pool
                // queda como prefetch (lead); la espera de abajo deja de hacer falta.
                if (LATTICE_LINEA) {
                    OrganelliumGpuRegionProducer.producirEnLinea(faltan,
                            cell.startX(), cell.startZ(),
                            cell.blocksX(), cell.blocksZ(),
                            cell.cellW(), cell.cellH(), cell.minYCell(), cell.cellCountY());
                } else {
                    OrganelliumGpuRegionProducer.requestAll(faltan,
                            cell.startX(), cell.startZ(),
                            cell.blocksX(), cell.blocksZ(),
                            cell.cellW(), cell.cellH(), cell.minYCell(), cell.cellCountY());
                }
                // [DELTA] (2026-10-26, ADR 0017) LA ESPERA DEL LATTICE. Hoy el pedido se encola en
                // un POOL de 2 hilos y esta funcion devolvia false en el acto: el chunk se iba a
                // vanilla aunque el lattice llegara 2 ms despues (medido: "pedido en curso" 679
                // veces seguidas, porCpu=716). Esperar AQUI es barato y es correcto: es UNA vez por
                // CELDA (16 chunks), no por chunk, y el lattice cuesta ~1-3 ms. Cotas: el flag
                // (default 50 ms) y la guarda de reentrada, que evita recursion en la espera. (⌒‿⌒)
                if (ESPERA_LATTICE_NS > 0L && !REINTENTANDO_LATTICE.get()) {
                    REINTENTANDO_LATTICE.set(Boolean.TRUE);
                    try {
                        long limite = System.nanoTime() + ESPERA_LATTICE_NS;
                        // [DELTA] (2026-10-26) SIN `Thread.sleep(1)`: LA GRANULARIDAD DEL RELOJ DE
                        // WINDOWS ES 15,6 ms. Medido: `medula=22-36 ms` y `rinon=18-27 ms` para unos
                        // kernels de 0,03-0,35 ms; dos vueltas de `sleep(1)` = ~31 ms. No era
                        // computo, era el temporizador del SO pagado en cada CELDA.
                        // Ahora: espera activa corta sobre la consulta BARATA (`esqueletoListo`, que
                        // solo mira `tieneCelda` por filler) y `empaquetarEsqueleto` UNA vez, solo
                        // cuando ya esta. El `sleep` queda como ultimo recurso para esperas largas.
                        // (￣ε￣＠)
                        long finSpin = System.nanoTime() + SPIN_LATTICE_NS;
                        while (System.nanoTime() < limite) {
                            if (esqueletoListo()) {
                                return empaquetarEsqueleto();   // rellena `packed` y devuelve true
                            }
                            if (System.nanoTime() < finSpin) {
                                Thread.onSpinWait();
                                continue;
                            }
                            try {
                                Thread.sleep(1L);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                                return false;
                            }
                        }
                    } finally {
                        REINTENTANDO_LATTICE.set(Boolean.FALSE);
                    }
                }
            }
            // [DELTA] (2026-10-26) SONDA DE RETICULA: el valor del CAMPO en la esquina compartida.
            // La esquina x=nx-1 de esta celda y la x=0 de su vecina son EL MISMO punto del mundo:
            // si no coinciden, el terreno se parte ahi (escalones de 16-24 bloques medidos en la
            // corona entre celdas vecinas). Comparar en el log por mundoX.
            if (!falta && SONDA_RETICULA.incrementAndGet() <= 40) {
                int nx = cell.nx();
                int ny = cell.ny();
                int nz = cell.nz();
                // A MEDIA ALTURA (y=0 es fondo: el campo ahi es constante y no dice nada).
                int j = ny / 2;
                int k = nz / 2;
                int idx0 = j * (nx * nz) + k * nx;
                int idxN = idx0 + (nx - 1);
                int mundoY = cell.minYCell() * cell.cellH() + j * cell.cellH();
                int mundoZ = cell.startZ() + k * cell.cellW();
                org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                        "[W-GPU reticula] celda({},{}) filler0 y={} z={}: x0(x={})={} xN(x={})={}",
                        cell.startX(), cell.startZ(), mundoY, mundoZ,
                        cell.startX(), packed[idx0],
                        cell.startX() + (nx - 1) * cell.cellW(), packed[idxN]);
            }
            if (!falta) {
                // [DELTA] (2026-10-26) LA RETICULA EN EL TECHO, EN EL JUEGO. Es la ultima pieza que
                // nunca se volco: el test (con la reticula del productor) da la superficie en 63..70
                // y el juego un pilar de 3 columnas en y=316..319. Si los nodos j=47/j=48 difieren
                // aqui de los del test, el problema esta en la reticula que llega al juego.
                if (Boolean.getBoolean("organellium.gpu.profiling")
                        && cell.startX() == -64 && cell.startZ() == 64
                        && SONDA_LATIZ.incrementAndGet() <= 2) {
                    int nx = cell.nx();
                    int nz = cell.nz();
                    for (int f = 0; f < fillerTrees.size(); f++) {
                        int base = f * cell.latSize();
                        org.slf4j.LoggerFactory.getLogger("Organellium-GPU").info(
                                "[W-GPU latiz] f={} i=14 k=0: j47={} j48={} | k=1: j47={} j48={}",
                                f,
                                packed[base + 14 + nx * 0 + nx * nz * 47],
                                packed[base + 14 + nx * 0 + nx * nz * 48],
                                packed[base + 14 + nx * 1 + nx * nz * 47],
                                packed[base + 14 + nx * 1 + nx * nz * 48]);
                    }
                }
            }
            return !falta;
        }

        /**
         * [DELTA] EL BIGOTE de la celda: la correccion de la barba de las estructuras, o
         * {@code null} si no hay ninguna cerca (el caso comun =&gt; no hay nada que subir).
         *
         * <p>La evalua la CPU (la geometria de las estructuras no es un campo posicional) y la
         * GPU la SUMA a la sustancia: la sustancia real es {@code medula + bigote}.
         */
        public float[] bigote(net.minecraft.world.level.StructureManager sm) {
            return OrganelliumCoralBigote.calcular(cell, sm);
        }
    }
}
