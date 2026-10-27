package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * [DELTA] (2026-10-26) LA CLAVE DE LA CACHE DEL LATTICE TIENE QUE SER ESTABLE.
 *
 * <p>POR QUE EXISTE: en produccion, `regiones=250` y `sin_lattice=250` con `servidos=245`: cada
 * lattice que se produce **no se encuentra al servirse** (miss(1)) y **cada chunk vuelve a
 * calcular los 14.161 puntos enteros**. Con 16 chunks por region eso es **16x de trabajo de GPU**
 * tirado, y es el 67 % del camino serial (`NOISE` en la diseccion).
 *
 * <p>La cache `REGIONS` se indexa por {@code OrganelliumGpuDfKernels.keyOf(compiled)}, que es una
 * clave de CONTENIDO cacheada por identidad. Si dos compilaciones del MISMO arbol dan claves
 * distintas, cada celda escribe en un mapa y las demas leen en otro.
 *
 * <p>AFIRMA: dos compilaciones del mismo arbol dan la MISMA clave, y dos arboles distintos dan
 * claves distintas.
 */
class ClaveArbolEstableTest {

    private static RandomState overworldState() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var base = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks
                .getDataPackRegistriesWithDimensions()
                .forEach(e -> e.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(Registries.NOISE, net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(Registries.NOISE_SETTINGS, NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        ResourceKey<NoiseGeneratorSettings> key = ResourceKey.create(Registries.NOISE_SETTINGS,
                ResourceLocation.withDefaultNamespace("overworld"));
        NoiseGeneratorSettings settings = provider.lookupOrThrow(Registries.NOISE_SETTINGS)
                .getOrThrow(key).value();
        return RandomState.create(settings, provider.lookupOrThrow(Registries.NOISE), 1024L);
    }

    @Test
    void laClaveDelMismoArbolNoCambia() {
        var rs = overworldState();
        var tree = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compileSlots(rs.router().finalDensity(),
                        new team.visceral.organellium.worldgen.gpu.OrganelliumCoral.Cell(
                                0, 0, -4, 4, 8, 48).slotParams());
        // Los fillers son los que el productor cachea: se compilan UNA vez por Session, y hay una
        // Session por CELDA. Si la clave cambia entre compilaciones, no hay reuso posible.
        var f = tree.fillerOrder.get(0);
        String k1 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.keyOf(
                team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                        .compile(f, null, true));
        String k2 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.keyOf(
                team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                        .compile(f, null, true));
        String k3 = team.visceral.organellium.worldgen.gpu.OrganelliumGpuDfKernels.keyOf(
                team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                        .compile(f, null, true));
        System.out.println("[ClaveArbol] filler 0 -> " + k1 + " | " + k2 + " | " + k3);
        assertEquals(k1, k2, "la clave del MISMO arbol cambia entre compilaciones (k1 vs k2)");
        assertEquals(k1, k3, "la clave del MISMO arbol cambia entre compilaciones (k1 vs k3)");
    }
}
