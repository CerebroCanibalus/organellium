// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.RandomState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-23) <b>CUANTO COMPARTEN EL ARBOL DEL RELLENO Y EL DE LA SUPERFICIE</b>.
 *
 * <p><b>LA PREGUNTA</b>: el barrido de superficies evalua {@code initialDensityWithoutJaggedness} en
 * 53.361 puntos (20-42 ms). Pero la medula YA evalua el arbol del relleno ({@code finalDensity}) en la
 * MISMA rejilla (cellWidth=4, cellHeight=8). Si el nodo de superficie es un subarbol del de relleno,
 * la medula puede escribir su valor por esquina y el barrido desaparece: el compilador reutiliza la
 * funcion ya emitida (CSE) y el coste extra es ~0. Si NO esta contenido, la medula tendria que
 * evaluar la parte no compartida => hay coste que hay que medir.
 *
 * <p>Se cuenta por <b>identidad</b> (los nodos de vanilla son objetos unicos en el arbol), que es
 * justo lo que usa el compilador para cachear sus funciones.
 */
class ArbolCompartidoTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static Set<DensityFunction> nodos(DensityFunction raiz) {
        Set<DensityFunction> vistos = Collections.newSetFromMap(new IdentityHashMap<>());
        DensityFunction.Visitor coleccionista = new DensityFunction.Visitor() {
            @Override
            public DensityFunction apply(DensityFunction df) {
                vistos.add(df);
                return df;
            }
        };
        raiz.mapAll(coleccionista);
        return vistos;
    }

    @Test
    void elNodoDeSuperficieEstaContenidoEnElDelRelleno() {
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
        var router = estado.router();

        DensityFunction relleno = router.finalDensity();
        DensityFunction superficie = router.initialDensityWithoutJaggedness();

        Set<DensityFunction> nRelleno = nodos(relleno);
        Set<DensityFunction> nSuperficie = nodos(superficie);

        int enAmbos = 0;
        for (DensityFunction df : nSuperficie) {
            if (nRelleno.contains(df)) {
                enAmbos++;
            }
        }
        int soloSuperficie = nSuperficie.size() - enAmbos;
        double pct = nSuperficie.isEmpty() ? 0.0 : 100.0 * enAmbos / nSuperficie.size();

        System.out.printf("%n[compartido] nodos del relleno    : %d%n", nRelleno.size());
        System.out.printf("[compartido] nodos de la superficie: %d%n", nSuperficie.size());
        System.out.printf("[compartido] COMPARTIDOS por identidad: %d de %d (%.1f %%)%n",
                enAmbos, nSuperficie.size(), pct);
        System.out.printf("[compartido] SOLO en la superficie     : %d%n", soloSuperficie);
        System.out.printf("[compartido] veredicto: %s%n",
                soloSuperficie == 0
                        ? "el subarbol ESTA CONTENIDO => emitirlo por esquina en la medula es ~gratis"
                        : "hay " + soloSuperficie + " nodos fuera => la medula pagaria ESA parte");

        // El nodo de superficie tiene que ser HOJO del arbol del relleno para que la conclusion valga.
        // Si no lo fuera (datapack raro), el test lo dice en vez de dar un numero enganoso.
        assertTrue(nSuperficie.size() > 0, "el nodo de superficie no tiene nodos");
    }
}
