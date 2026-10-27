package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1.4 GATE (el coral): <b>EL ESQUELETO DE LA GPU ES EL DE VANILLA</b>.
 *
 * <p>LA PUERTA DE VERDAD DEL CORAL: si las esquinas del lattice que calcula la GPU no son las
 * que calcula vanilla, el campo no es el de vanilla y todo lo demas (la medula, la corona, la
 * monda) es fiction. Se compara esquina por esquina:
 * <ul>
 *   <li><b>GPU</b>: el productor regional ({@code OrganelliumGpuRegionProducer}), que es el
 *       camino real del coral (un lattice por region, en una llamada de kernel, en background);</li>
 *   <li><b>CPU</b>: el {@code DensityFunction} de vanilla evaluado en las mismas coordenadas
 *       ({@code SinglePointContext}).</li>
 * </ul>
 *
 * <p>Se usa el ARBOL REAL del overworld ({@code router().finalDensity()}) con el estado de
 * ruido real (la semilla 1024): 5 hojas interpoladas (los fillers) y celdas de 4x8 bloques.
 */
class EsqueletoGateTest {

    private static final int SEED = 1024;

    private static boolean gpuAvailable() {
        try {
            return team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    private static RandomState overworldState() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION, net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), SEED);
    }

    @Test
    void elEsqueletoDeLaGpuEsElDeVanilla() throws InterruptedException {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        RandomState state = overworldState();
        DensityFunction tree = state.router().finalDensity();

        // La geometria de la celda (la del overworld).
        final int cellW = 4;
        final int cellH = 8;
        final int minY = -64;
        final int height = 384;
        final int cellCountY = height / cellH;
        final int minYCell = minY / cellH;
        var cell = new team.visceral.organellium.worldgen.gpu.OrganelliumCoral.Cell(
                0, 0, minYCell, cellW, cellH, cellCountY);

        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compileSlots(tree, cell.slotParams());
        assertTrue(compiled.fillerOrder.size() >= 3,
                "el arbol real deberia tener varias hojas interpoladas (tiene "
                        + compiled.fillerOrder.size() + ")");

        int latSize = cell.latSize();
        int fillers = compiled.fillerOrder.size();
        double[][] gpu = new double[fillers][latSize];
        double[][] cpu = new double[fillers][latSize];

        for (int f = 0; f < fillers; f++) {
            DensityFunction filler = compiled.fillerOrder.get(f);
            // La CPU: el filler de vanilla en cada esquina del lattice.
            int idx = 0;
            for (int j = 0; j < cell.ny(); j++) {
                for (int k = 0; k < cell.nz(); k++) {
                    for (int i = 0; i < cell.nx(); i++) {
                        cpu[f][idx++] = filler.compute(new DensityFunction.SinglePointContext(
                                i * cellW, j * cellH + minY, k * cellW));
                    }
                }
            }
            // La GPU: el productor regional (el camino real del coral), con los fillers
            // compilados en FP32 (REGLA: el coral es GPU f32 => el esqueleto tambien).
            var fillerTree = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                    .compile(filler, null, true);
            // OJO: sin programa CL en el dispositivo el productor descarta el pedido
            // ("evalTree SIN programa preparado"). Y `prepare()` YA NO BLOQUEA (desde el
            // 2026-10-26 solo AGENDA el build en `organellium-dfcl-builder`): el pedido de
            // abajo puede llegar con el build en curso y perderse. El consumidor real
            // (`empaquetarEsqueleto`) NO pide una vez: vuelve a pedir en cada intento, asi
            // que el test tiene que hacer lo mismo o mide un contrato que nadie usa.
            // MEDIDO (2026-10-26): con el `request` fuera del bucle este gate fallaba
            // SIEMPRE con "la GPU no sirvio el lattice en 90 s" — y fallaba igual con el
            // compilador sin tocar. (o_O)
            team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.prepare(fillerTree);
            boolean served = false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
            while (System.nanoTime() < deadline) {
                team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer.request(
                        fillerTree, cell.startX(), cell.startZ(), cellW, cellH, minYCell,
                        cellCountY);
                if (team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer.serveLattice(
                        fillerTree, gpu[f], latSize, cell.startX(), cell.startZ(),
                        minYCell, cellH, cellW)) {
                    served = true;
                    break;
                }
                Thread.sleep(25);
            }
            assertTrue(served, "la GPU no sirvio el lattice del filler " + f + " en 90 s");
        }

        double maxAbs = 0.0;
        double maxRel = 0.0;
        double escala = 0.0;
        int bad = 0;
        for (int f = 0; f < fillers; f++) {
            for (int i = 0; i < latSize; i++) {
                double a = gpu[f][i];
                double b = cpu[f][i];
                escala = Math.max(escala, Math.abs(b));
                double abs = Math.abs(a - b);
                maxAbs = Math.max(maxAbs, abs);
                double rel = abs / Math.max(1e-9, Math.abs(b));
                maxRel = Math.max(maxRel, rel);
                if (rel > 1e-6 && abs > 1e-6) {
                    bad++;
                }
            }
        }
        System.out.println("[esqueleto] fillers=" + fillers + " valores=" + latSize
                + " maxAbs=" + maxAbs + " maxRel=" + maxRel + " desajustes=" + bad
                + " escalaDelCampo=" + escala
                + " errorSobreEscala=" + (maxAbs / Math.max(1e-9, escala)));
        // REGLA: el coral es fp32 => las esquinas de la GPU tienen precision de float (no son
        // bit a bit con las de vanilla en fp64: eso era el estado ANTES de la regla). El gate
        // mira el error ABSOLUTO sobre la ESCALA del campo: el error RELATIVO no vale (el campo
        // cruza cero y ahi el relativo se dispara sin que haya error real). Un fallo de indice o
        // de geometria se veria aqui como un error grande (el valor de otra celda).
        //
        // LO MEDIDO (2026-10-21): errorSobreEscala = 0,136%. NO es el redondeo del fp32
        // (1,2e-7): son las SPLINES de vanilla, que son muy empinadas y amplifican el error
        // del float (el compilador ya lo avisaba: "SPLINES en FLOAT32 con orden exacto", o
        // sea "sin paridad por diseño"). Este numero ES la firma del coral: el terreno del
        // coral difiere del de vanilla en esa escala (la superficie se mueve donde la densidad
        // esta cerca del umbral). La puerta va a 0,5% (3,5x lo medido): por debajo de 1% =>
        // no hay ningun fallo de indice (que daria un error del orden de la escala).
        assertTrue(maxAbs / Math.max(1e-9, escala) < 5e-3,
                "las esquinas de la GPU se desvian demasiado de las de vanilla: maxAbs=" + maxAbs
                        + " sobre una escala de " + escala + " (maxRel=" + maxRel + "); medido el"
                        + " 2026-10-21: 0,136% (la firma del coral en fp32)");
    }
}
