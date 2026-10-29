// [DELTA] (2026-10-28) - Module: neoforge
//
// PREDICCION DE POSICIONES DE ARBOLES: la pieza que ABRE LA VENTANA.
//
// POR QUE EXISTE (demostrado en G37): el lote de arboles solo se cierra con el ULTIMO arbol del
// chunk, asi que el despacho no podia ir antes del final de `applyBiomeDecoration` y la espera
// (4,13 ms por despacho) caia entera dentro de FEATURES. No habia ventana que solapar y por eso ni
// los buffers persistentes ni un hilo de copia podian pagar.
//
// Aqui se recorre la MISMA cadena que recorrera vanilla, sobre un RNG PROPIO sembrado igual, ANTES de
// que corran las features. Con las posiciones en la mano el despacho se pide al PRINCIPIO de
// `applyBiomeDecoration` y se recoge al final de `generateFeatures`: la ventana es la fase entera
// (~8,6 ms) contra una espera de 4,13 ms.
//
// COMO SE REPLICA SIN INVENTAR NADA:
//   - `ChunkGenerator.applyBiomeDecoration` siembra la decoracion con
//     `setDecorationSeed(semillaNivel, origenX, origenZ)` y DESPUES, por cada PlacedFeature,
//     `setFeatureSeed(decoracion, indice, paso)` — que RESIEMBRA. O sea: cada feature es una funcion
//     pura de (semilla, indice, paso, estado del mundo). No hay contaminacion entre features.
//   - `WorldgenRandom.setFeatureSeed(d, i, k)` es literalmente `setSeed(d + i + 10000*k)`.
//   - Los modificadores NO se reimplementan: se LLAMAN (`PlacementModifier.getPositions`).
//
// LOS ARBOLES NO SIEMPRE SON `TreeFeature` (esto costo una corrida): `trees_plains` es un
// `RandomSelectorFeature` que sortea entre `oak` y `fancy_oak`, que si son `TreeFeature`. Por eso se
// resuelven los selectores replicando SU codigo, que consume RNG:
//   - `RandomSelectorFeature`: `nextFloat()` por entrada hasta que una gana; si no, la de defecto.
//   - `SimpleRandomSelectorFeature`: `nextInt(tamano)`.
// Si aparece una feature que no sabemos recorrer, la prediccion del chunk ENTERA se descarta
// (`sinPrediccion`) en vez de adivinar: adivinar aqui es un mundo mal generado.
//
// LA PREDICCION ES UN AVISO, NO UNA VERDAD: `ArbolesConector` compara cada posicion real con la
// predicha y, si no coincide, recalcula ESE arbol con el oraculo CPU. El mundo sale identico tanto si
// acierta como si falla; lo unico que cambia es cuanto se aprovecha el lote.
//
// Lo que SI puede divergir y se declara: los modificadores leen el mundo (heightmap, bioma, bloque), y
// entre la prediccion y la corrida real otros pasos colocan bloques. Si eso mueve una posicion, el
// contador de fallidos lo delata — no se esconde. (mu_mu)
package team.visceral.organellium.worldgen.features;

import team.visceral.organellium.worldgen.Sondas;

import it.unimi.dsi.fastutil.ints.IntArraySet;
import it.unimi.dsi.fastutil.ints.IntSet;
import it.unimi.dsi.fastutil.objects.ObjectArraySet;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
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
import net.minecraft.world.level.levelgen.feature.Feature;
import net.minecraft.world.level.levelgen.feature.WeightedPlacedFeature;
import net.minecraft.world.level.levelgen.feature.RandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.SimpleRandomSelectorFeature;
import net.minecraft.world.level.levelgen.feature.TreeFeature;
import net.minecraft.world.level.levelgen.feature.configurations.RandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.SimpleRandomFeatureConfiguration;
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration;
import net.minecraft.world.level.levelgen.placement.PlacedFeature;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import net.minecraft.world.level.levelgen.placement.PlacementModifier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class ArbolesPredictor {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Arboles");

    private static volatile boolean avisado;

    /** Sonda de arranque: tres lineas que dicen si la enumeracion encuentra arboles. (o_-) */
    private static final AtomicInteger SONDA = new AtomicInteger();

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
        int vistos = 0;
        int arbolesF = 0;
        int indicesTotal = 0;
        for (int paso = 0; paso < pasos.size(); paso++) {
            FeatureSorter.StepFeatureData datos = pasos.get(paso);
            IntSet indices = new IntArraySet();
            for (Holder<Biome> bioma : biomas) {
                List<HolderSet<PlacedFeature>> lista =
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
            indicesTotal += indices.size();
            int[] orden = indices.toIntArray();
            Arrays.sort(orden);
            for (int indice : orden) {
                if (indice < 0 || indice >= datos.features().size()) {
                    continue;
                }
                vistos++;
                PlacedFeature pf = datos.features().get(indice);
                if (!esDeArbol(pf)) {
                    continue;
                }
                arbolesF++;
                WorldgenRandom rng = new WorldgenRandom(new XoroshiroRandomSource(0L));
                rng.setFeatureSeed(semilla, indice, paso);
                predecirPlaced(nivel, generador, rng, pf, origen, salida);
            }
        }
        // SONDA con nombre propio: `vistos=0` acusa la enumeracion (pasos/biomas/indices);
        // `arbolesF=0` acusa el reconocimiento (selectores); `peticiones=0` acusa los modificadores.
        // Fuera de todo `if` de otra bandera. (o_-)
        if (Sondas.ON && SONDA.incrementAndGet() <= 3) {
            LOGGER.info("[arboles] pred chunk={} pasos={} biomas={} indices={} vistos={} arbolesF={}"
                    + " peticiones={}", cp, pasos.size(), biomas.size(), indicesTotal, vistos,
                    arbolesF, salida.size());
        }
        return salida;
    }

    // ------------------------------------------------------------------
    // Recorrido fiel de PlacedFeature -> ConfiguredFeature -> selectores
    // ------------------------------------------------------------------

    /** Recorre una PlacedFeature como vanilla: modificadores y despues la feature. (^o^) */
    private static void predecirPlaced(WorldGenLevel nivel, ChunkGenerator generador, WorldgenRandom rng,
                                       PlacedFeature pf, BlockPos origen,
                                       List<ArbolesGpu.Peticion> salida) {
        PlacementContext ctx = new PlacementContext(nivel, generador, Optional.of(pf));
        Stream<BlockPos> posiciones = Stream.of(origen);
        for (PlacementModifier modificador : pf.placement()) {
            posiciones = posiciones.flatMap(p -> modificador.getPositions(ctx, rng, p));
        }
        // El flujo se jala PEREZOSO, igual que vanilla: los modificadores ven el RNG en el mismo punto
        // en que lo verian de verdad, intercalado con el consumo de cada feature. (o_-)
        posiciones.forEach(p -> predecirConfigured(nivel, generador, rng, pf.feature().value(), p, salida));
    }

    /** La feature en si, resolviendo selectores. Consume RNG EXACTAMENTE como su `place`. (x_x) */
    private static void predecirConfigured(WorldGenLevel nivel, ChunkGenerator generador,
                                           WorldgenRandom rng, ConfiguredFeature<?, ?> cf, BlockPos pos,
                                           List<ArbolesGpu.Peticion> salida) {
        Feature<?> f = cf.feature();
        if (f instanceof TreeFeature && cf.config() instanceof TreeConfiguration config) {
            ArbolesConector.Decision d = ArbolesConector.decidir(config, rng, pos, nivel);
            if (d != null) {
                salida.add(d.peticion());
            }
            return;
        }
        if (f instanceof RandomSelectorFeature && cf.config() instanceof RandomFeatureConfiguration r) {
            for (WeightedPlacedFeature w : r.features) {
                if (rng.nextFloat() < w.chance) {
                    predecirPlaced(nivel, generador, rng, w.feature.value(), pos, salida);
                    return;
                }
            }
            predecirPlaced(nivel, generador, rng, r.defaultFeature.value(), pos, salida);
            return;
        }
        if (f instanceof SimpleRandomSelectorFeature
                && cf.config() instanceof SimpleRandomFeatureConfiguration s) {
            int i = rng.nextInt(s.features.size());
            predecirPlaced(nivel, generador, rng, s.features.get(i).value(), pos, salida);
            return;
        }
        // No sabemos recorrerla sin colocarla. Se descarta la prediccion del chunk entero: adivinar
        // aqui seria un mundo mal generado, y eso no se negocia. (x_x)
        throw new IllegalStateException("feature no predecible: " + f.getClass().getSimpleName());
    }

    // ------------------------------------------------------------------
    // Reconocimiento: esta PlacedFeature puede acabar en un arbol?
    // ------------------------------------------------------------------

    private static boolean esDeArbol(PlacedFeature pf) {
        return esDeArbol(pf.feature().value());
    }

    private static boolean esDeArbol(ConfiguredFeature<?, ?> cf) {
        Feature<?> f = cf.feature();
        if (f instanceof TreeFeature) {
            return true;
        }
        if (f instanceof RandomSelectorFeature && cf.config() instanceof RandomFeatureConfiguration r) {
            for (WeightedPlacedFeature w : r.features) {
                if (esDeArbol(w.feature.value())) {
                    return true;
                }
            }
            return esDeArbol(r.defaultFeature.value());
        }
        if (f instanceof SimpleRandomSelectorFeature
                && cf.config() instanceof SimpleRandomFeatureConfiguration s) {
            for (Holder<PlacedFeature> h : s.features) {
                if (esDeArbol(h.value())) {
                    return true;
                }
            }
        }
        return false;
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
