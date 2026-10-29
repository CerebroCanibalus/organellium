// [DELTA] (2026-10-28) - Module: neoforge
//
// PREDICCION DE POSICIONES DE ARBOLES: la pieza que ABRE LA VENTANA.
//
// POR QUE EXISTE (demostrado en G37): el lote de arboles solo se cierra con el ULTIMO arbol del
// chunk, asi que el despacho no podia ir antes del final de `applyBiomeDecoration` y la espera
// (4,13 ms por despacho) caia entera dentro de FEATURES. No habia ventana que solapar y por eso ni
// los buffers persistentes ni un hilo de copia podian pagar.
//
// Aqui se recorre la MISMA cadena de modificadores de `PlacedFeature` que recorrera vanilla, sobre un
// RNG PROPIO sembrado igual, ANTES de que corran las features. Con las posiciones en la mano el
// despacho se pide al PRINCIPIO de `applyBiomeDecoration` y se recoge al final de `generateFeatures`:
// la ventana es la fase entera (~8,6 ms) contra una espera de 4,13 ms.
//
// COMO SE REPLICA SIN INVENTAR NADA:
//   - `ChunkGenerator.applyBiomeDecoration` siembra la decoracion con
//     `setDecorationSeed(semillaNivel, origenX, origenZ)` y DESPUES, por cada PlacedFeature,
//     `setFeatureSeed(decoracion, indice, paso)` — que RESIEMBRA. O sea: cada feature es una funcion
//     pura de (semilla, indice, paso, estado del mundo). No hay contaminacion entre features.
//   - `WorldgenRandom.setFeatureSeed(d, i, k)` es literalmente `setSeed(d + i + 10000*k)`, asi que
//     reconstruir el estado es exacto y barato.
//   - Los modificadores NO se reimplementan: se LLAMAN (`PlacementModifier.getPositions`). Replicar
//     `CountPlacement`/`HeightmapPlacement`/`BiomeFilter` a mano seria una copia con fecha de
//     caducidad; llamarlos es la verdad.
//
// LA PREDICCION ES UN AVISO, NO UNA VERDAD: `ArbolesConector` compara cada posicion real con la
// predicha y, si no coincide, recalcula ESE arbol con el oraculo CPU. El mundo sale identico tanto si
// acierta como si falla; lo unico que cambia es cuanto se aprovecha el lote. Los contadores
// (`acertados`/`fallidos`/`sobrantes`/`faltantes`) dicen cual de las dos cosas esta pasando.
//
// Lo que SI puede divergir y se declara: los modificadores leen el mundo (heightmap, bioma, bloque), y
// entre la prediccion y la corrida real otros pasos colocan bloques. Si eso mueve una posicion, el
// contador de fallidos lo delata — no se esconde. (mu_mu)
package team.visceral.organellium.worldgen.features;

import it.unimi.dsi.fastutil.ints.IntArraySet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.FeatureSorter;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.XoroshiroRandomSource;
import net.minecraft.world.level.levelgen.feature.ConfiguredFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ArbolesPredictor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Arboles");

    private static volatile boolean avisado;

    private ArbolesPredictor() {
    }

    /**
     * Las posiciones donde vanilla intentara un arbol en este chunk, EN ORDEN.
     *
     * @return la lista de peticiones predichas (vacia si no hay arboles), o `null` si la prediccion
     *         no se pudo hacer (el llamador se queda sin ventana y cae al camino de siempre). (o_-)
     */
    public static List<ArbolesGpu.Peticion> predecir(WorldGenLevel nivel, ChunkGenerator generador,
                                                     ChunkAccess chunk) {
        try {
            return predecir0(nivel, generador, chunk);
        } catch (Throwable t) {
            if (!avisado) {
                avisado = true;
                LOGGER.warn("[arboles] prediccion no disponible ({}); se vuelve al despacho en fase",
                        t.toString());
            }
            return null;
        }
    }

    private static List<ArbolesGpu.Peticion> predecir0(WorldGenLevel nivel, ChunkGenerator generador,
                                                       ChunkAccess chunk) {
        ChunkPos cp = chunk.getPos();
        BlockPos origen = SectionPos.of(cp, nivel.getMinSection()).origin();

        // La semilla de decoracion se reconstruye igual que vanilla: mismo RNG, misma entrada.
        WorldgenRandom decoracion = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long semilla = decoracion.setDecorationSeed(nivel.getSeed(), origen.getX(), origen.getZ());

        List<FeatureSorter.StepFeatureData> pasos = generador.featuresPerStep.get();
        if (pasos.isEmpty()) {
            return List.of();
        }

        Set<Holder<Biome>> biomas = biomasDe(nivel, cp);
        biomas.retainAll(generador.getBiomeSource().possibleBiomes());
        if (biomas.isEmpty()) {
            return List.of();
        }

        List<ArbolesGpu.Peticion> salida = new ArrayList<>();
        for (int paso = 0; paso < pasos.size(); paso++) {
            FeatureSorter.StepFeatureData datos = pasos.get(paso);
            IntSet indices = new IntArraySet();
            for (Holder<Biome> bioma : biomas) {
                List<net.minecraft.core.HolderSet<PlacedFeature>> lista =
                        generador.getBiomeGenerationSettings(bioma).features();
                if (paso >= lista.size()) {
                    continue;
                }
                lista.get(paso).stream().map(Holder::value)
                        .forEach(pf -> indices.add(datos.indexMapping().applyAsInt(pf)));
            }
            if (indices.isEmpty()) {
                continue;
            }
            int[] orden = indices.toIntArray();
            Arrays.sort(orden);
            for (int indice : orden) {
                if (indice < 0 || indice >= datos.features().size()) {
                    continue;
                }
                PlacedFeature pf = datos.features().get(indice);
                ConfiguredFeature<?, ?> cf = pf.feature().value();
                if (!(cf.feature() instanceof TreeFeature) || !(cf.config() instanceof TreeConfiguration config)) {
                    continue;
                }
                predecirFeature(nivel, generador, pf, config, semilla, indice, paso, origen, salida);
            }
        }
        return salida;
    }

    /** Una PlacedFeature de arbol: su cadena de modificadores, recorrida con SU semilla. (^o^) */
    private static void predecirFeature(WorldGenLevel nivel, ChunkGenerator generador,
                                        PlacedFeature pf, TreeConfiguration config, long semilla,
                                        int indice, int paso, BlockPos origen,
                                        List<ArbolesGpu.Peticion> salida) {
        WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(0L));
        rng.setFeatureSeed(semilla, indice, paso);

        PlacementContext ctx = new PlacementContext(nivel, generador, Optional.of(pf));
        Stream<BlockPos> posiciones = Stream.of(origen);
        for (PlacementModifier modificador : pf.placement()) {
            posiciones = posiciones.flatMap(p -> modificador.getPositions(ctx, rng, p));
        }
        // MISMO orden de consumo que la corrida real: vanilla llama a `feature.place` por cada
        // posicion y nosotros, al cancelarlo, gastamos 3 sorteos fijos. El flujo se jala perezoso,
        // asi que los modificadores ven el RNG en el mismo punto que lo verian de verdad. (o_-)
        posiciones.forEach(p -> {
            ArbolesConector.Decision d = ArbolesConector.decidir(config, rng, p, nivel);
            if (d != null) {
                salida.add(d.peticion());
            }
        });
    }

    /**
     * Los biomas del area 3x3, igual que vanilla. Se lee la PALETA de cada seccion (64 entradas de
     * bioma), no los 4096 bloques: es la unica forma de que esto no cueste mas que lo que ahorra.
     * (x_x)
     */
    private static Set<Holder<Biome>> biomasDe(WorldGenLevel nivel, ChunkPos cp) {
        Set<Holder<Biome>> set = new ObjectArraySet<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) {
                ChunkAccess vecino = nivel.getChunk(cp.x + dx, cp.z + dz);
                for (LevelChunkSection seccion : vecino.getSections()) {
                    seccion.getBiomes().getAll(set::add);
                }
            }
        }
        return set;
    }
}
