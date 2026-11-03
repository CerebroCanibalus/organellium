package team.visceral.organellium.gpu;

import net.minecraft.world.level.levelgen.synth.BlendedNoise;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

/** Dump del fuente CL generado para inspeccion de build errors. */
class DumpClSourceTest {

    static {
        System.setProperty("organellium.gpu.fp32", "true");
    }


    public static void main(String[] args) throws Exception {
        run();
    }

    @Test
    void dump() throws Exception {
        run();
    }

    private static void run() throws Exception {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        var bn = BlendedNoise.createUnseeded(0.25, 0.125, 80.0, 160.0, 1.0);
        var compiled = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler.compile(bn);
        Path out = Path.of(System.getProperty("java.io.tmpdir"), "dfcl-dump.cl");
        Files.writeString(out, compiled.kernelSource);
        System.out.println("DUMP -> " + out);

        // Arbol overworld real (el que mata el compilador del driver).
        var base = net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(
                net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        var clonerFactory = new net.minecraft.core.Cloner.Factory();
        net.neoforged.neoforge.registries.DataPackRegistriesHooks.getDataPackRegistriesWithDimensions()
                .forEach(e -> e.runWithArguments(clonerFactory::addCodec));
        var patched = new net.minecraft.core.RegistrySetBuilder()
                .add(net.minecraft.core.registries.Registries.NOISE,
                        net.minecraft.data.worldgen.NoiseData::bootstrap)
                .add(net.minecraft.core.registries.Registries.DENSITY_FUNCTION,
                        net.minecraft.world.level.levelgen.NoiseRouterData::bootstrap)
                .add(net.minecraft.core.registries.Registries.NOISE_SETTINGS,
                        net.minecraft.world.level.levelgen.NoiseGeneratorSettings::bootstrap)
                .buildPatch(base, base, clonerFactory);
        var provider = patched.full();
        var key = net.minecraft.resources.ResourceKey.create(
                net.minecraft.core.registries.Registries.NOISE_SETTINGS,
                net.minecraft.resources.ResourceLocation.withDefaultNamespace("overworld"));
        var settings = provider.lookupOrThrow(
                net.minecraft.core.registries.Registries.NOISE_SETTINGS).getOrThrow(key).value();
        var rs = net.minecraft.world.level.levelgen.RandomState.create(settings,
                provider.lookupOrThrow(net.minecraft.core.registries.Registries.NOISE), 1024L);
        var big = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compile(rs.router().finalDensity());
        Path out2 = Path.of(System.getProperty("java.io.tmpdir"), "dfcl-overworld-fp32.cl");
        Files.writeString(out2, big.kernelSource);
        System.out.println("DUMP OVERWORLD -> " + out2 + " (" + big.kernelSource.length() + " chars)");

        // [DELTA] (2026-11-03) EL ARBOL DEL TABLERO, que es el que se despacha en el camino
        // caliente (`precargarTablero` / `esperaFaltantes`). Es OTRO arbol que `finalDensity` y
        // no estaba volcado: sin esto, "el arbol" del censo y el del volcado no son el mismo.
        var tablero = team.visceral.organellium.worldgen.gpu.OrganelliumDfClCompiler
                .compile(rs.router().initialDensityWithoutJaggedness());
        Path out3 = Path.of(System.getProperty("java.io.tmpdir"), "dfcl-tablero-fp32.cl");
        Files.writeString(out3, tablero.kernelSource);
        System.out.println("DUMP TABLERO -> " + out3 + " (" + tablero.kernelSource.length()
                + " chars, memoSlots=" + tablero.memoSlots + ")");
    }
}
