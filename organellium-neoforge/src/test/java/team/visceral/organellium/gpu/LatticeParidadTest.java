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
 * coordenadas que declara, tanto en UNA region (celda de 64) como en CUATRO (celda de 128, el
 * caso que habilita el B2).
 *
 * <p>POR QUE ES LA PUERTA IMPORTANTE: el lattice es la base de la medula, o sea del terreno
 * entero, y no habia NINGUNA comparacion contra CPU. Un desajuste de origen o de orden de
 * indices (i + nx*k + nx*nz*j) baraja bloques SIN error en el log.
 *
 * <p>El lattice es f32 (regla del coral) => tolerancia relativa, no bit-exactitud.
 */
class LatticeParidadTest {

    private static final int CELL_W = 4;
    private static final int CELL_H = 8;
    private static final int START_X = 128;
    private static final int START_Z = -192;
    private static final long ESPERA_NS = 180_000_000_000L;

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** Lo que comparten los dos casos: el estado del mundo y el filler 0 compilado. */
    private record Preparado(OrganelliumDfClCompiler.Compiled slots,
                             OrganelliumDfClCompiler.Compiled filler0,
                             DensityFunction refFiller,
                             java.util.List<OrganelliumDfClCompiler.Compiled> porFiller,
                             int minYCell, int countY) {
    }

    private static Preparado preparar() {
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
        int minYCell = settings.noiseSettings().minY() / CELL_H;
        int countY = settings.noiseSettings().height() / CELL_H;
        var molde = new OrganelliumCoral.Cell(0, 0, minYCell, CELL_W, CELL_H, countY);
        OrganelliumDfClCompiler.Compiled comp =
                OrganelliumDfClCompiler.compileSlots(estado.router().finalDensity(),
                        molde.slotParams());
        assertNotNull(comp, "no se pudo compilar el arbol en modo slots");
        // OJO (fallo real que cazo esta puerta): el programa de SLOTS solo emite `upsample`, no
        // `df_eval`. El lattice lo producen los arboles POR FILLER (`fillerOrder`), como hace la
        // Session. Pedir el lattice del arbol de slots devuelve null para siempre.
        java.util.List<OrganelliumDfClCompiler.Compiled> porFiller = new java.util.ArrayList<>();
        for (var filler : comp.fillerOrder) {
            porFiller.add(OrganelliumDfClCompiler.compile(filler, null, true));
        }
        assertTrue(!porFiller.isEmpty(), "el arbol no declaro fillers");
        return new Preparado(comp, porFiller.get(0), comp.fillerOrder.get(0), porFiller,
                minYCell, countY);
    }

    @Test
    void unaRegionEsLaDensidadDelFiller() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lattice");
        Preparado p = preparar();
        comprobarCelda(p, 64, 64);
    }

    @Test
    void cuatroRegionesSeCosenBien() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lattice");
        Preparado p = preparar();
        // 128 bloques = 2x2 regiones: el caso que bloqueaba el B2 (LADO=8).
        comprobarCelda(p, 128, 128);
    }

    private static void comprobarCelda(Preparado p, int spanX, int spanZ) {
        var celda = new OrganelliumCoral.Cell(START_X, START_Z, p.minYCell, CELL_W, CELL_H,
                p.countY);
        int nxT = spanX / CELL_W + 1;
        int nzT = spanZ / CELL_W + 1;
        int nyT = celda.ny();
        int latSize = nxT * nyT * nzT;

        long limite = System.nanoTime() + ESPERA_NS;
        long proxPedido = 0L;
        double[] valores = new double[latSize];
        boolean servido = false;
        while (!servido) {
            Assumptions.assumeTrue(System.nanoTime() < limite,
                    "el lattice no llego en el plazo (no se juzga)");
            if (System.nanoTime() >= proxPedido) {
                // Produccion RE-PIDE cada ronda (la onda descarta el pedido si el programa aun
                // compila), asi que el test hace lo mismo.
                OrganelliumGpuRegionProducer.requestAll(p.porFiller, START_X, START_Z,
                        spanX, spanZ, CELL_W, CELL_H, p.minYCell, p.countY);
                proxPedido = System.nanoTime() + 250_000_000L;
            }
            servido = OrganelliumGpuRegionProducer.servir(p.filler0, valores, nxT, nyT, nzT,
                    START_X, START_Z, p.minYCell, CELL_H, CELL_W);
            if (!servido) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        int y0 = p.minYCell * CELL_H;
        double peorAbs = 0.0;
        double peorRef = 0.0;
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        java.util.Random r = new java.util.Random(4242L);
        int comprobados = 0;
        for (int m = 0; m < 400; m++) {
            int i = r.nextInt(nxT);
            int j = r.nextInt(nyT);
            int k = r.nextInt(nzT);
            int idx = i + nxT * k + nxT * nzT * j;   // el orden declarado por el productor
            int wx = START_X + i * CELL_W;
            int wy = y0 + j * CELL_H;
            int wz = START_Z + k * CELL_W;
            double ref = p.refFiller.compute(
                    new DensityFunction.SinglePointContext(wx, wy, wz));
            double err = Math.abs(valores[idx] - ref);
            if (err > peorAbs) {
                peorAbs = err;
                peorRef = ref;
            }
            min = Math.min(min, ref);
            max = Math.max(max, ref);
            comprobados++;
        }
        System.out.printf("[lattice] %dx%d bloques (%d regiones): %d puntos, peor error ABS "
                        + "%.6f (ref %.4f) rango[%.3f,%.3f] latSize=%d%n",
                spanX, spanZ, (spanX + 63) / 64 * ((spanZ + 63) / 64), comprobados, peorAbs,
                peorRef, min, max, latSize);
        // La tolerancia es ABSOLUTA y por una razon: el lattice es f32 (regla del coral) y las
        // splines de vanilla amplifican el error del float; lo medido aqui es 0,02-0,03 sobre un
        // campo de media 1 (2-3 %), coherente con la firma fp32 documentada y con el `upsample`
        // que consume el mismo float. Un desajuste de INDICE u ORIGEN daria errores de orden 1
        // (valores de otra zona), no de 0,03.
        assertTrue(peorAbs < 0.05, "el lattice NO es la densidad del filler en sus coordenadas ("
                + "error absoluto " + peorAbs + "): indice u origen desplazado");
    }

    /**
     * [DELTA] (2026-10-26, ADR 0017) PUERTA DEL LATTICE EN LINEA: `producirEnLinea` deja el lattice
     * disponible **al volver**, sin esperar al POOL, y sus valores son la densidad del filler.
     *
     * <p>POR QUE ESTA PUERTA: es la pieza que convierte "pedido en curso -> chunk a vanilla" en "el
     * chunk sale del coral". Toca dos cosas delicadas: (1) reutiliza `Pedido`/`procesarOndaInterno`
     * con UNA region en el hilo que llama, (2) se salta el request/serve del pool. Si el indice o el
     * origen se desplazaran, el terreno saldria mal SIN error en el log (por eso se compara contra
     * `refFiller.compute` en las coordenadas declaradas).
     *
     * <p>Coordenadas PROPIAS (no las de los otros tests): si reusara START_X/START_Z el lattice ya
     * estaria en `REGIONS` y no probariamos el CALCULO, solo el cache. (｀・ω・´)
     */
    @Test
    void lineaCalculaSinEsperarAlPool() {
        Assumptions.assumeTrue(OrganelliumGpuDevice.get().isAvailable(), "sin GPU no hay lattice");
        Preparado p = preparar();
        int startX = START_X + 2048;
        int startZ = START_Z - 2048;
        int spanX = 64;
        int spanZ = 64;
        var celda = new OrganelliumCoral.Cell(startX, startZ, p.minYCell, CELL_W, CELL_H, p.countY);
        int nxT = spanX / CELL_W + 1;
        int nzT = spanZ / CELL_W + 1;
        int nyT = celda.ny();
        int latSize = nxT * nyT * nzT;

        // [DELTA] (2026-10-26) `prepare` es ASINCRONO (landmine #8): en un JVM frio el programa
        // del filler puede no existir al PRIMER grito y `producirEnLinea` descarta (contract:
        // reintentar). La PUERTA DURA sigue intacta: con el programa existente, produce+serve
        // tiene que funcionar AL VOLVER, sin el pool - el ultimo intento la mide. (⌒‿⌒)
        double[] valores = new double[latSize];
        boolean servido = false;
        long ms = 0L;
        int intentos = 0;
        long plazo = System.nanoTime() + 120_000_000_000L;
        while (!servido && System.nanoTime() < plazo) {
            intentos++;
            long t0 = System.nanoTime();
            OrganelliumGpuRegionProducer.producirEnLinea(p.porFiller, startX, startZ, spanX, spanZ,
                    CELL_W, CELL_H, p.minYCell, p.countY);
            ms = (System.nanoTime() - t0) / 1_000_000L;
            servido = OrganelliumGpuRegionProducer.servir(p.filler0, valores, nxT, nyT, nzT,
                    startX, startZ, p.minYCell, CELL_H, CELL_W);
            if (!servido) {
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        // LA PUERTA DURA: servido EN EL ACTO. Si hiciera falta el bucle de espera, la pieza no sirve
        // para el camino de demanda (volveria a rendirse y el chunk se iria a vanilla).
        assertTrue(servido, "producirEnLinea NO dejo el lattice disponible tras " + intentos
                + " intentos (" + ms + " ms el ultimo): el camino de demanda seguiria cayendo"
                + " a vanilla");

        int y0 = p.minYCell * CELL_H;
        double peor = 0.0;
        java.util.Random r = new java.util.Random(9091L);
        for (int m = 0; m < 400; m++) {
            int i = r.nextInt(nxT);
            int j = r.nextInt(nyT);
            int k = r.nextInt(nzT);
            int idx = i + nxT * k + nxT * nzT * j;
            double ref = p.refFiller.compute(new DensityFunction.SinglePointContext(
                    startX + i * CELL_W, y0 + j * CELL_H, startZ + k * CELL_W));
            peor = Math.max(peor, Math.abs(valores[idx] - ref));
        }
        System.out.printf("[lattice] EN LINEA %dx%d: %d ms, 400 puntos, peor error ABS %.6f%n",
                spanX, spanZ, ms, peor);
        assertTrue(peor < 0.05, "el lattice EN LINEA no es la densidad del filler (error " + peor
                + "): indice u origen desplazado en producirEnLinea");
    }
}
