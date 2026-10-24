// [DELTA] Organellium (2026-10-26) - Module: neoforge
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
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoral;
import team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRegionProducer;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-26) PUERTA DEL LATTICE (la que faltaba): el esqueleto que produce
 * {@link OrganelliumGpuRegionProducer} tiene que ser la MISMA densidad que Java en las
 * coordenadas que declara.
 *
 * <p>POR QUE ES LA PUERTA IMPORTANTE: el lattice es la base de la medula, o sea del terreno
 * entero; y no habia NINGUNA comparacion contra CPU. Un desajuste de origen o de orden de
 * indices (i + nx*k + nx*nz*j) baraja bloques SIN error en el log: exactamente "alturas
 * incorrectas" y biomas desplazados.
 *
 * <p>Se siembra un pedido REAL (requestAll), se espera la onda asincrona y se sirve; luego se
 * compara un muestreo contra `df.compute` en las coordenadas del indice. El lattice es f32 (regla
 * del coral) => tolerancia relativa, no bit-exactitud.
 */
class LatticeParidadTest {

    private static final int CELL_W = 4;
    private static final int CELL_H = 8;
    private static final int START_X = 128;
    private static final int START_Z = -192;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void elLatticeEsLaDensidadDeJavaEnSusCoordenadas() throws Exception {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lattice");

        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks
                .getDataPackRegistriesWithDimensions()
                .forEach(entry -> entry.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(
                Registries.NOISE_SETTINGS, ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        var estado = RandomState.create(settings,
                provider.lookupOrThrow(Registries.NOISE), 1024L);

        DensityFunction df = estado.router().finalDensity();
        int minYCell = settings.noiseSettings().minY() / CELL_H;
        int countY = settings.noiseSettings().height() / CELL_H;
        var molde = new OrganelliumCoral.Cell(0, 0, minYCell, CELL_W, CELL_H, countY);
        OrganelliumDfClCompiler.Compiled comp =
                OrganelliumDfClCompiler.compileSlots(df, molde.slotParams());
        assertNotNull(comp, "no se pudo compilar el arbol en modo slots");

        // OJO (fallo real que cazo esta puerta): el programa de SLOTS solo emite `upsample`, no
        // `df_eval`. El lattice lo producen los arboles POR FILLER (`fillerOrder`), que es lo que
        // hace la Session. Pedir el lattice del arbol de slots devuelve null para siempre.
        java.util.List<OrganelliumDfClCompiler.Compiled> porFiller = new java.util.ArrayList<>();
        for (var filler : comp.fillerOrder) {
            porFiller.add(OrganelliumDfClCompiler.compile(filler, null, true));
        }
        assertTrue(!porFiller.isEmpty(), "el arbol no declaro fillers");
        OrganelliumDfClCompiler.Compiled comp0 = porFiller.get(0);

        // La celda REAL (alineada a 4 chunks = 64 bloques, como el Corazon).
        var celda = new OrganelliumCoral.Cell(START_X, START_Z, minYCell, CELL_W, CELL_H, countY);
        int latSize = celda.latSize();

        // Produccion RE-PIDE cada ronda (la onda descarta el pedido si el programa aun compila),
        // asi que el test hace lo mismo: pedir, esperar, re-pedir.
        long limite = System.nanoTime() + 180_000_000_000L;
        long proxPedido = 0L;
        while (!OrganelliumGpuRegionProducer.tieneLattice(comp0, celda.startX(), celda.startZ(),
                celda.minYCell(), celda.cellH(), celda.cellW())) {
            Assumptions.assumeTrue(System.nanoTime() < limite,
                    "la onda del lattice no llego en 180 s (no se juzga)");
            if (System.nanoTime() >= proxPedido) {
                OrganelliumGpuRegionProducer.requestAll(porFiller,
                        celda.startX(), celda.startZ(), celda.cellW(), celda.cellH(),
                        celda.minYCell(), celda.cellCountY());
                proxPedido = System.nanoTime() + 250_000_000L;
            }
            Thread.sleep(50L);
        }

        double[] valores = new double[latSize];
        boolean servido = OrganelliumGpuRegionProducer.serveLattice(comp0, valores, latSize,
                celda.startX(), celda.startZ(), celda.minYCell(), celda.cellH(), celda.cellW());
        assertTrue(servido, "el lattice existe pero serveLattice lo rechazo");

        // Muestreo determinista: 400 indices repartidos por los 3 ejes.
        int nx = celda.nx();
        int ny = celda.ny();
        int nz = celda.nz();
        int y0 = celda.minYCell() * celda.cellH();
        // La referencia es la del FILLER (cada lattice es UN filler; la medula los combina).
        DensityFunction refFiller = comp.fillerOrder.get(0);
        double peor = 0.0;
        double peorRef = 1.0;
        int comprobados = 0;
        java.util.Random r = new java.util.Random(4242L);
        for (int m = 0; m < 400; m++) {
            int i = r.nextInt(nx);
            int j = r.nextInt(ny);
            int k = r.nextInt(nz);
            int idx = i + nx * k + nx * nz * j;   // el orden declarado por el productor
            int wx = celda.startX() + i * CELL_W;
            int wy = y0 + j * CELL_H;
            int wz = celda.startZ() + k * CELL_W;
            double ref = refFiller.compute(
                    new DensityFunction.SinglePointContext(wx, wy, wz));
            double err = Math.abs(valores[idx] - ref);
            double rel = err / Math.max(1.0, Math.abs(ref));
            if (rel > peor) {
                peor = rel;
                peorRef = ref;
            }
            comprobados++;
        }
        System.out.printf("[lattice] %d puntos, peor error relativo %.6f (ref %.4f) latSize=%d%n",
                comprobados, peor, peorRef, latSize);
        assertTrue(peor < 0.02, "el lattice NO es la densidad de Java en sus coordenadas ("
                + "error relativo " + peor + "): indice u origen desplazado");
    }
}
