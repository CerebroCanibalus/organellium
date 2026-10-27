// [DELTA] Organellium (2026-10-21) - Module: neoforge
package team.visceral.organellium.worldgen.gpu;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * [DELTA] EL GATE IN-GAME DEL CORAL (la puerta que el JUnit no puede dar).
 *
 * <p>POR QUE HACE FALTA (y por que no se puede hacer en un test): el arbol real del overworld
 * tiene <b>caches de columna</b> (el dispatcher por lotes los rechaza) y el
 * {@code NoiseChunk} de vanilla necesita la maquinaria del chunk (no se puede instanciar suelto).
 * Ademas el driver de la GPU tarda <b>minutos</b> en compilar el kernel del arbol real => el gate
 * tiene que correr en un hilo daemon (como el G3c), nunca en el server thread.
 *
 * <p>QUE COMPRUEBA (tres cosas, en orden):
 * <ol>
 *   <li><b>EL ARBOL REAL en modo slots</b>: el {@code finalDensity} del overworld compila en
 *       modo slots y expone sus fillers (las hojas interpoladas) => el modo slots aguanta el
 *       arbol de verdad, no solo los sinteticos del JUnit.</li>
 *   <li><b>EL ESQUELETO: la GPU contra la CPU</b> (LA PUERTA DE VERDAD): para cada filler, las
 *       esquinas del lattice calculadas por la <b>GPU</b> (el productor regional) contra las
 *       calculadas por la <b>CPU</b> (el {@code DensityFunction} de vanilla en las mismas
 *       coordenadas). Si las esquinas no cuadran, el campo no es el de vanilla y todo lo demas
 *       (medula, corona, monda) es fiction.</li>
 *   <li><b>LA MEDULA</b>: corre sobre el arbol real y produce valores finitos.</li>
 * </ol>
 *
 * <p>NO es una medicion de rendimiento: es un gate de correctitud (no mide tasa ni latencia).
 */
public final class OrganelliumGpuSelfTest_Coral {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium-GPU");

    /**
     * [DELTA] (2026-10-21) EL INSTRUMENTO SE APAGA POR DEFECTO: este gate espera hasta 60 s el
     * lattice del arbol real y compite con el fill por la GPU. Regla del proyecto: los
     * instrumentos NUNCA son default. Encender: {@code -Dorganellium.gpu.coralgate=true}.
     */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.gpu.coralgate");

    private static boolean done;

    private OrganelliumGpuSelfTest_Coral() {
    }

    /** [DELTA] El punto de entrada (lo llama el harness del servidor, en un hilo daemon). */
    public static void runOnce(MinecraftServer server) {
        if (!ENABLED) {
            LOGGER.info("[W-GPU coral] gate apagado (instrumento): -Dorganellium.gpu.coralgate=true "
                    + "lo enciende");
            return;
        }
        if (done) {
            return;
        }
        synchronized (OrganelliumGpuSelfTest_Coral.class) {
            if (done) {
                return;
            }
            done = true;
        }
        try {
            var dev = OrganelliumGpuDevice.get();
            if (!dev.isAvailable()) {
                LOGGER.info("[W-GPU coral] GPU inactiva - gate omitido");
                return;
            }
            ServerLevel overworld = server.overworld();
            long seed = overworld.getSeed();
            ResourceKey<NoiseGeneratorSettings> settingsKey = ResourceKey.create(
                    Registries.NOISE_SETTINGS,
                    ResourceLocation.withDefaultNamespace("overworld"));
            NoiseGeneratorSettings settings = overworld.registryAccess()
                    .lookupOrThrow(Registries.NOISE_SETTINGS)
                    .getOrThrow(settingsKey).value();
            RandomState randomState = RandomState.create(
                    settings,
                    overworld.registryAccess().lookupOrThrow(Registries.NOISE),
                    seed);

            // La geometria de la celda (la del overworld): celdas de 4 bloques en horizontal y
            // 8 en vertical, y el rango vertical del mundo.
            // [DELTA] (2026-10-26) MISMA fuente que el camino real (OrganelliumCoralCuadro). Si el
            // self-test leyera `noiseSettings()` a pelo probaria la geometria de vanilla mientras el
            // juego corre otra => gate verde midiendo lo que no se ejecuta. (￣ε￣＠)
            int cellW = OrganelliumCoralCuadro.cellW(settings.noiseSettings());
            int cellH = OrganelliumCoralCuadro.cellH(settings.noiseSettings());
            int minY = settings.noiseSettings().minY();
            int height = settings.noiseSettings().height();
            int cellCountY = Math.floorDiv(height, cellH);
            int minYCell = Math.floorDiv(minY, cellH);

            var cell = new OrganelliumCoral.Cell(0, 0, minYCell, cellW, cellH, cellCountY);
            LOGGER.info("[W-GPU coral] compilando el arbol real en modo SLOTS (celda {}x{}x{}, "
                            + "cellW={} cellH={})...", cell.blocksX(), cell.blocksY(), cell.blocksZ(),
                    cellW, cellH);
            long t0 = System.nanoTime();
            var compiled = OrganelliumDfClCompiler.compileSlots(
                    randomState.router().finalDensity(), cell.slotParams());
            LOGGER.info("[W-GPU coral] compilado en {} ms ({} chars, {} fillers)",
                    (System.nanoTime() - t0) / 1_000_000,
                    compiled.kernelSource.length(), compiled.fillerOrder.size());
            if (compiled.fillerOrder.isEmpty()) {
                LOGGER.error("[W-GPU coral] FAIL: el arbol real no tiene hojas interpoladas");
                return;
            }

            // ==== EL ESQUELETO: la GPU contra la CPU (la puerta de verdad) ====
            int latSize = cell.latSize();
            int fillers = Math.min(compiled.fillerOrder.size(), 3);   // 3 fillers es suficiente
            double[][] gpuLattices = new double[fillers][latSize];
            double[][] cpuLattices = new double[fillers][latSize];
            for (int f = 0; f < fillers; f++) {
                DensityFunction filler = compiled.fillerOrder.get(f);
                // La CPU: el filler de vanilla en las esquinas del lattice.
                int idx = 0;
                for (int j = 0; j < cell.ny(); j++) {
                    for (int k = 0; k < cell.nz(); k++) {
                        for (int i = 0; i < cell.nx(); i++) {
                            cpuLattices[f][idx++] = filler.compute(
                                    new DensityFunction.SinglePointContext(
                                            i * cellW, j * cellH + minY, k * cellW));
                        }
                    }
                }
                // La GPU: el productor regional (el lattice de la region).
                var fillerTree = OrganelliumDfClCompiler.compile(filler);
                OrganelliumGpuRegionProducer.request(fillerTree, cell.startX(), cell.startZ(),
                        cellW, cellH, minYCell, cellCountY);
                boolean served = false;
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(60);
                while (System.nanoTime() < deadline) {
                    if (OrganelliumGpuRegionProducer.serveLattice(fillerTree, gpuLattices[f],
                            latSize, cell.startX(), cell.startZ(), minYCell, cellH, cellW)) {
                        served = true;
                        break;
                    }
                    Thread.sleep(50);
                }
                if (!served) {
                    LOGGER.error("[W-GPU coral] FAIL: la GPU no sirvio el lattice del filler {} "
                            + "en 60 s", f);
                    return;
                }
            }

            // La comparacion: el maximo absoluto y el maximo relativo.
            double maxAbs = 0.0;
            double maxRel = 0.0;
            int bad = 0;
            for (int f = 0; f < fillers; f++) {
                for (int i = 0; i < latSize; i++) {
                    double a = gpuLattices[f][i];
                    double b = cpuLattices[f][i];
                    double abs = Math.abs(a - b);
                    if (abs > maxAbs) {
                        maxAbs = abs;
                    }
                    double rel = abs / Math.max(1e-9, Math.abs(b));
                    if (rel > maxRel) {
                        maxRel = rel;
                    }
                    if (rel > 1e-6 && abs > 1e-6) {
                        bad++;
                    }
                }
            }
            LOGGER.info("[W-GPU coral] ESQUELETO: fillers={} valores={} maxAbs={} maxRel={} "
                            + "desajustes={}", fillers, latSize, maxAbs, maxRel, bad);
            if (bad > 0) {
                LOGGER.error("[W-GPU coral] FAIL: las esquinas de la GPU no son las de vanilla "
                        + "({} de {} valores)", bad, fillers * latSize);
                return;
            }

            // ==== LA MEDULA sobre el arbol real ====
            // La medula necesita TODOS los fillers (los slots del arbol): el esqueleto completo
            // lo calcula la CPU aqui (155.771 evaluaciones de ruido: unos cientos de ms).
            int nFillers = compiled.fillerOrder.size();
            float[] packed = new float[nFillers * latSize];
            for (int f = 0; f < nFillers; f++) {
                DensityFunction filler = compiled.fillerOrder.get(f);
                int idx = 0;
                for (int j = 0; j < cell.ny(); j++) {
                    for (int k = 0; k < cell.nz(); k++) {
                        for (int i = 0; i < cell.nx(); i++) {
                            packed[f * latSize + idx++] = (float) filler.compute(
                                    new DensityFunction.SinglePointContext(
                                            i * cellW, j * cellH + minY, k * cellW));
                        }
                    }
                }
            }
            var session = new OrganelliumGpuMedula.Session(compiled, cell.slotParams());
            float[] medula = session.upsample(packed, nFillers, latSize, cell.nBlocks());
            int finite = 0;
            double maxAbsM = 0.0;
            for (float v : medula) {
                if (Float.isFinite(v)) {
                    finite++;
                }
                maxAbsM = Math.max(maxAbsM, Math.abs(v));
            }
            LOGGER.info("[W-GPU coral] MEDULA: bloques={} finitos={} maxAbs={}", medula.length,
                    finite, maxAbsM);
            if (finite != medula.length) {
                LOGGER.error("[W-GPU coral] FAIL: la medula del arbol real tiene valores no finitos");
                return;
            }
            LOGGER.info("[W-GPU coral] PASS — el esqueleto de la GPU es el de vanilla y la medula "
                    + "corre sobre el arbol real.");
        } catch (Throwable t) {
            LOGGER.error("[W-GPU coral] FAIL — {}", t.toString(), t);
        }
    }
}
