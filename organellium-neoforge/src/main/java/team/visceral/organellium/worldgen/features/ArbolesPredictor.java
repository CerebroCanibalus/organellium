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
import net.minecraft.world.level.levelgen.Heightmap;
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
        // [DELTA] (2026-10-31) LOS BIOMAS SE PIDEN DENTRO DEL TRY: `biomasDe` lee los chunks 3x3 y
        // puede lanzar (un vecino que no esta). Antes vivia dentro de `predecir0` y por eso estaba
        // cubierto; al sacarlo a la firma se quedaria FUERA del catch y una excepcion de biomas
        // subiria hasta el paso de features del worldgen. (x_x)
        List<ArbolesConector.Decision> decisiones;

        try {
            decisiones = predecirDecisiones(nivel, generador, chunk.getPos(),
                    biomasDe(nivel, chunk.getPos()));
        } catch (Throwable t) {
            if (!avisado) {
                avisado = true;
                LOGGER.warn("[arboles] biomas del chunk no disponibles ({}); sin prediccion",
                        t.toString());
            }

            return null;
        }

        if (decisiones == null) {
            return null;
        }

        List<ArbolesGpu.Peticion> peticiones = new ArrayList<>(decisiones.size());

        for (ArbolesConector.Decision d : decisiones) {
            peticiones.add(d.peticion());
        }

        return peticiones;
    }

    /**
     * [DELTA] (2026-10-31, A5) LAS DECISIONES COMPLETAS (peticion + tronco + hoja).
     *
     * <p>`ArbolesGpu.producirDirecto` devuelve los bloques marcados (1 = tronco, 2 = hoja), pero no
     * los `BlockState`: esos salen de la decision. Escribir en el almacen necesita las dos cosas, asi
     * que la prediccion tiene que devolver la DECISION entera y no solo la peticion. (o_-)</p>
     */
    public static List<ArbolesConector.Decision> predecirDecisiones(WorldGenLevel nivel,
                                                                   ChunkGenerator generador,
                                                                   ChunkPos cp,
                                                                   Set<Holder<Biome>> biomas) {
        try {
            return predecir0(nivel, generador, cp, biomas);
        } catch (Throwable t) {
            if (!avisado) {
                avisado = true;
                LOGGER.warn("[arboles] prediccion no disponible ({}); se vuelve al despacho en fase",
                        t.toString());
            }
            return null;
        }
    }

    /**
     * [DELTA] (2026-10-31, A5) LAS POSICIONES DE UN CHUNK QUE NO EXISTE.
     *
     * <p>Es el camino del LOD: la celda la produjo el kombinat y nunca fue un chunk, asi que no hay
     * paletas de bioma que leer. Los biomas se sacan del `BiomeSource` (con el `Climate.Sampler`, o
     * sea el ruido, SIN generar nada) muestreando la superficie del area 3x3. La altura y el bloque
     * los contesta el `WorldGenLevel` que se le pase (`NivelSuelto`, apoyado en el almacen). (o_-)</p>
     */
    public static List<ArbolesConector.Decision> predecirCelda(WorldGenLevel nivel,
                                                               ChunkGenerator generador, ChunkPos cp) {
        return predecirDecisiones(nivel, generador, cp, biomasDelArea(nivel, generador, cp));
    }

    private static List<ArbolesConector.Decision> predecir0(WorldGenLevel nivel, ChunkGenerator generador,
                                                            ChunkPos cp, Set<Holder<Biome>> biomas) {
        BlockPos origen = SectionPos.of(cp, nivel.getMinSection()).origin();

        // La semilla de decoracion se reconstruye igual que vanilla: mismo RNG, misma entrada.
        WorldgenRandom decoracion = new WorldgenRandom(new XoroshiroRandomSource(0L));
        long semilla = decoracion.setDecorationSeed(nivel.getSeed(), origen.getX(), origen.getZ());

        List<FeatureSorter.StepFeatureData> pasos = generador.featuresPerStep.get();
        if (pasos.isEmpty()) {
            return List.of();
        }

        biomas.retainAll(generador.getBiomeSource().possibleBiomes());
        if (biomas.isEmpty()) {
            return List.of();
        }

        List<ArbolesConector.Decision> salida = new ArrayList<>();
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
                                       List<ArbolesConector.Decision> salida) {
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
                                           List<ArbolesConector.Decision> salida) {
        Feature<?> f = cf.feature();
        if (f instanceof TreeFeature && cf.config() instanceof TreeConfiguration config) {
            ArbolesConector.Decision d = ArbolesConector.decidir(config, rng, pos, nivel);
            if (d != null) {
                salida.add(d);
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

    /**
     * [DELTA] (2026-10-31, A5) LOS BIOMAS DEL AREA 3x3 SIN CHUNKS.
     *
     * <p>Vanilla lee la UNION de las paletas de bioma de los 3x3 chunks. Una celda del LOD no tiene
     * ni un chunk, asi que se MUESTREA el ruido: `BiomeSource.getNoiseBiome` con el
     * `Climate.Sampler` (que es puro ruido, no genera nada) en la resolucion de quart del area
     * (48x48 bloques = 12x12 quarts) y a la altura de la SUPERFICIE de cada columna.</p>
     *
     * <p><b>POR QUE A LA SUPERFICIE Y NO EN TODO EL Y.</b> Muestrear la columna entera serian
     * 48x48x96 = 221.000 muestras por chunk. Lo que decide si un arbol se planta es el bioma de
     * SUPERFICIE (`BiomeFilter` mira el bioma en la posicion del arbol), asi que muestrear ahi es lo
     * que hace falta y ademas es barato (144 muestras). Los biomas de cueva no aportan arboles: si
     * entraran en el conjunto, sus features se enumerarian para que el filtro las rechace. (o_-)</p>
     */
    private static Set<Holder<Biome>> biomasDelArea(WorldGenLevel nivel, ChunkGenerator generador,
                                                    ChunkPos cp) {
        Set<Holder<Biome>> set = new ObjectArraySet<>();

        int qx0 = (cp.getMinBlockX() - 16) >> 2;
        int qz0 = (cp.getMinBlockZ() - 16) >> 2;
        int minY = nivel.getMinBuildHeight();

        for (int dx = 0; dx < 12; dx++) {
            for (int dz = 0; dz < 12; dz++) {
                int bx = ((qx0 + dx) << 2) + 2;   // el centro del quart, en bloques (o_-)
                int bz = ((qz0 + dz) << 2) + 2;
                int y = nivel.getHeight(Heightmap.Types.WORLD_SURFACE_WG, bx, bz);
                set.add(nivel.getBiome(new BlockPos(bx, Math.max(minY, y - 1), bz)));
            }
        }

        set.retainAll(generador.getBiomeSource().possibleBiomes());

        return set;
    }
}
