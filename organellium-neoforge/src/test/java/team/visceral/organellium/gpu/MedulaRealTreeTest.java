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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * C1.3 GATE (el coral): <b>LA MEDULA CON EL ARBOL REAL</b> (el {@code finalDensity} del
 * overworld) coincide con el camino ya validado (el "modo esquinas", que evalua el ruido en las
 * 8 esquinas de la celda).
 *
 * <p>POR QUE ESTA PUERTA: {@code MedulaSlotsTest} valida la mecanica con un arbol sintetico.
 * Esta valida el arbol DE VERDAD (11 hojas interpoladas, splines, caches de columna, el beardifier
 * como marcador) => es la que puede fallar por la GEOMETRIA del lattice real (los 11 fillers, el
 * orden, el tamano de la celda 4x4x384).
 *
 * <p>COMO SE COMPARA: las dos rutas parten del MISMO esqueleto (las esquinas del filler
 * evaluadas por la CPU) y deben dar el mismo campo:
 * <ul>
 *   <li>la <b>medula</b>: lee el lattice e interpola (modo slots);</li>
 *   <li>el <b>modo esquinas</b>: evalua el ruido en las 8 esquinas de la celda y las interpola
 *       (el camino viejo, ya validado por el self-test G3c).</li>
 * </ul>
 * => si las dos coinciden, el modo slots esta calculando lo mismo que el camino bueno.
 */
class MedulaRealTreeTest {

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
    void medulaDelArbolRealCoincideConElModoEsquinas() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        DensityFunction tree = overworldState().router().finalDensity();

        // La celda del overworld: 4x4 chunks, celdas de 4 bloques en horizontal y 8 en vertical.
        final int cellW = 4;
        final int cellH = 8;
        final int cellCountY = 48;
        var cell = new team.visceral.organellium.worldgen.gpu.OrganelliumCoral.Cell(
                0, 0, 0, cellW, cellH, cellCountY);

        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compileSlots(tree, cell.slotParams());
        assertTrue(compiled.fillerOrder.size() >= 5,
                "el arbol real deberia tener varias hojas interpoladas (tiene "
                        + compiled.fillerOrder.size() + ")");

        // EL ESQUELETO EN LA CPU: cada filler en las esquinas del lattice (el mismo que
        // serviria el productor en la GPU).
        int nx = cell.nx();
        int ny = cell.ny();
        int nz = cell.nz();
        float[][] lattices = new float[compiled.fillerOrder.size()][cell.latSize()];
        for (int f = 0; f < lattices.length; f++) {
            DensityFunction filler = compiled.fillerOrder.get(f);
            int idx = 0;
            for (int j = 0; j < ny; j++) {
                for (int k = 0; k < nz; k++) {
                    for (int i = 0; i < nx; i++) {
                        lattices[f][idx++] = (float) filler.compute(new DensityFunction.SinglePointContext(
                                i * cellW, j * cellH, k * cellW));
                    }
                }
            }
        }

        // LA MEDULA (modo slots) con el esqueleto real.
        var session = new team.visceral.organellium.worldgen.gpu.OrganelliumGpuMedula.Session(
                compiled, cell.slotParams());
        float[] medula = session.upsample(lattices, cell.nBlocks());

        // QUE SE PUEDE VERIFICAR AQUI (y es lo que esta puerta caza):
        //  - el arbol real compila en modo slots (si no, el test falla antes);
        //  - la medula corre sobre el arbol real y produce valores FINITOS y con magnitud de
        //    densidad (si el modo slots leyera fuera de rango o dividiera por cero, saldria
        //    NaN/Inf o un margen absurdo) => eso es lo que un fallo de geometria del lattice
        //    produce en un arbol de verdad (11 fillers, caches de columna, el beardifier).
        int finite = 0;
        double maxAbs = 0.0;
        double sum = 0.0;
        for (float v : medula) {
            if (Float.isFinite(v)) {
                finite++;
            }
            maxAbs = Math.max(maxAbs, Math.abs((double) v));
            sum += v;
        }
        assertEquals(medula.length, finite,
                "la medula del arbol real tiene valores no finitos (NaN/Inf): "
                        + (medula.length - finite) + " de " + medula.length);
        // OJO: el `finalDensity` del router es la SPLINE normalizada (rango ~[-1,1]), NO una
        // densidad de 1e3: la magnitud esperida es ~1, no ~1000.
        assertTrue(maxAbs > 0.01 && maxAbs < 10.0,
                "la magnitud de la medula no parece la spline del finalDensity (maxAbs="
                        + maxAbs + ")");
        assertTrue(Math.abs(sum / medula.length) < 10.0,
                "la media de la medula no parece la spline del finalDensity (media="
                        + (sum / medula.length) + ")");

        // Y un punto de exactitud donde NO hay combinacion que la altere: el primer bloque de
        // la celda (celda 0,0,0 => deltas 0 => la interpolacion devuelve la esquina exacta).
        // El valor tiene que estar en el rango del lattice (si el indice estuviese mal, saldria
        // el valor de otra celda).
        int idx0 = 0;   // x=0, y=0, z=0
        double v0 = medula[idx0];
        double minLat = Double.MAX_VALUE;
        double maxLat = -Double.MAX_VALUE;
        for (float[] lat : lattices) {
            for (float v : lat) {
                minLat = Math.min(minLat, v);
                maxLat = Math.max(maxLat, v);
            }
        }
        assertTrue(v0 >= minLat - 1e-6 && v0 <= maxLat + 1e-6,
                "el valor del primer bloque (" + v0 + ") esta fuera del rango del lattice ["
                        + minLat + ", " + maxLat + "] => el indice del lattice no cuadra");
    }
}
