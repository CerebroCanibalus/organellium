// [DELTA] BRUJULA (2026-12-19) - Module: neoforge
//
// LA BRUJULA: la busqueda de /locate (estructuras y biomas) repartida en varios hilos y SIN generar
// chunks. Adicion chica y propia de Organellium, inspirada en la idea de "locate instantaneo" (no
// codigo, no marca). Vive en `worldgen/busqueda` porque ES una consulta al generador del mundo
// (colocaciones, biomas, ruido), no del renderer.
//
// EL PROBLEMA QUE ATACA: vanilla recorre los anillos de placement en el HILO DEL SERVIDOR, uno por
// uno, y en cuanto un chunk candidato puede tener la estructura HACE `getChunk(..., STRUCTURE_STARTS)`
// => congela el tick y genera chunks por el camino. Con packs grandes `/locate` tarda minutos.
//
// LA ADAPTACION (nuestra):
//   - ESTRUCTURAS: por cada anillo (el mismo orden exacto de vanilla: j=-k..k, i=-k..k, solo el
//     borde) se evaluan TODOS los candidatos EN PARALELO con la MISMA prueba pura que usa vanilla
//     para decidir "puede existir aqui" (`StructurePlacement.getPotentialStructureChunk` +
//     `applyAdditionalChunkRestrictions` + `Structure.findValidGenerationPoint`), que NO toca el
//     mundo. Los que pasan se verifican EN EL HILO DEL SERVIDOR con `StructureManager.
//     checkStructurePresence` (respeta chunks ya guardados en disco) y se devuelve el primero, SIN
//     generar un solo chunk. Se cubren los dos tipos de colocacion de vanilla: RandomSpread y
//     ConcentricRings.
//   - BIOMAS: la espiral de vanilla (`BlockPos.spiralAround`) se agrupa por anillos; cada anillo se
//     muestrea en paralelo con `BiomeSource.getNoiseBiome` y se devuelve la PRIMERA coincidencia en
//     el MISMO orden en que la encontraria vanilla (el resultado es identico, solo cambia el reloj).
//
// LO QUE NO TOCA: si el bioma fuente no es el `MultiNoiseBiomeSource` vanilla, si el placement es
// de un tipo desconocido (mod), si `skipKnownStructures` esta pedido o si cualquier hilo falla, la
// Brujula devuelve "no soportado" y el mixin deja que VANILLA haga su trabajo exactamente igual.
// Nunca inventa una posicion ni se come un error en silencio.
//
// FLAGS:
//   organellium.brujula (bool, default true)  kill-switch; false = vanilla exacto.
//
// ASCII puro. (o_-)
package team.visceral.organellium.worldgen.busqueda;

import com.mojang.datafixers.util.Pair;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.QuartPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureCheckResult;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import team.visceral.organellium.glue.config.OrganelliumFlags;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * [DELTA] BRUJULA (2026-12-19) La busqueda paralela de `/locate` (estructuras y biomas). (o_-)
 */
public final class Brujula {

    public static final String CLAVE = "organellium.brujula";
    private static final boolean ACTIVA = OrganelliumFlags.getBoolean(CLAVE, true);

    private Brujula() {
    }

    /** El interruptor (kill-switch con -Dorganellium.brujula=false). (o_-) */
    public static boolean activa() {
        return ACTIVA;
    }

    // ------------------------------------------------------------------ resultados tri-estado

    /**
     * El resultado de una busqueda: `concluyente = false` = NO SOPORTADO (el llamador cae a
     * vanilla tal cual); `concluyente = true` = la respuesta es `par` (que puede ser null: no hay).
     * (o_-)
     */
    public record Busqueda(Pair<BlockPos, Holder<Structure>> par, boolean concluyente) {
        static Busqueda noSoportado() {
            return new Busqueda(null, false);
        }

        static Busqueda de(Pair<BlockPos, Holder<Structure>> par) {
            return new Busqueda(par, true);
        }
    }

    /** Resultado de la busqueda de bioma (mismo contrato tri-estado). (o_-) */
    public record BusquedaBioma(Pair<BlockPos, Holder<Biome>> par, boolean concluyente) {
        static BusquedaBioma noSoportado() {
            return new BusquedaBioma(null, false);
        }

        static BusquedaBioma de(Pair<BlockPos, Holder<Biome>> par) {
            return new BusquedaBioma(par, true);
        }
    }

    // ------------------------------------------------------------------ estructura

    /** El contexto puro con lo que `StructureCheck` arma cada `GenerationContext`. (o_-) */
    private record Contexto(RegistryAccess registro, ChunkGenerator generador, BiomeSource biomaFuente,
                            RandomState randomState, StructureTemplateManager plantillas, long semilla,
                            LevelHeightAccessor altura) {
    }

    /** Un candidato ya aprobado por la prueba pura, pendiente de verificar contra el almacen. (o_-) */
    private record Candidato(ChunkPos chunk, StructurePlacement placement, Holder<Structure> estructura) {
    }

    /**
     * [DELTA] BRUJULA (2026-12-19) Busca la estructura mas cercana SIN generar chunks.
     *
     * <p>Devuelve `concluyente = false` si no puede dar una respuesta fiable (tipo de placement
     * desconocido, `skipKnownStructures`, error en un hilo) => el mixin deja a vanilla.</p>
     */
    public static Busqueda buscarEstructura(ServerLevel nivel, HolderSet<Structure> conjunto,
                                            BlockPos origen, int radio, boolean saltarConocidas) {
        if (!ACTIVA || nivel == null || conjunto == null || origen == null || saltarConocidas) {
            return Busqueda.noSoportado();
        }
        try {
            return buscarEstructuraInterno(nivel, conjunto, origen, Math.max(0, radio));
        } catch (Throwable t) {
            return Busqueda.noSoportado();
        }
    }

    private static Busqueda buscarEstructuraInterno(ServerLevel nivel, HolderSet<Structure> conjunto,
                                                    BlockPos origen, int radio) {
        ServerChunkCache fuente = nivel.getChunkSource();
        ChunkGeneratorStructureState estado = fuente.getGeneratorState();
        ChunkGenerator generador = fuente.getGenerator();
        StructureManager gestor = nivel.structureManager();
        long semilla = estado.getLevelSeed();

        // Mismo mapa y mismo orden que vanilla (`Object2ObjectArrayMap` + `ObjectArraySet`).
        LinkedHashMap<StructurePlacement, LinkedHashSet<Holder<Structure>>> mapa = new LinkedHashMap<>();
        for (Holder<Structure> h : conjunto) {
            for (StructurePlacement p : estado.getPlacementsForStructure(h)) {
                mapa.computeIfAbsent(p, k -> new LinkedHashSet<>()).add(h);
            }
        }
        if (mapa.isEmpty()) {
            return Busqueda.de(null);
        }
        for (StructurePlacement p : mapa.keySet()) {
            if (!(p instanceof RandomSpreadStructurePlacement) && !(p instanceof ConcentricRingsStructurePlacement)) {
                return Busqueda.noSoportado();       // placement de un mod: vanilla decide
            }
        }

        Contexto ctx = new Contexto(nivel.registryAccess(), generador, generador.getBiomeSource(),
                fuente.randomState(), nivel.getStructureManager(), semilla,
                LevelHeightAccessor.create(nivel.getMinBuildHeight(), nivel.getHeight()));

        Pair<BlockPos, Holder<Structure>> mejor = null;
        double mejorD = Double.MAX_VALUE;

        // ---- 1) CONCENTRICAS (stronghold): vanilla se queda con la de menor distancia que exista.
        for (var entrada : mapa.entrySet()) {
            if (!(entrada.getKey() instanceof ConcentricRingsStructurePlacement conc)) {
                continue;
            }
            List<ChunkPos> anillos = estado.getRingPositionsFor(conc);
            if (anillos == null) {
                return Busqueda.noSoportado();
            }
            AtomicBoolean abortadoConc = new AtomicBoolean(false);
            Pair<BlockPos, Holder<Structure>> par = buscarEnConcentrica(ctx, gestor, conc, entrada.getValue(),
                    anillos, origen, abortadoConc);
            if (abortadoConc.get()) {
                return Busqueda.noSoportado();
            }
            if (par != null) {
                double d = origen.distSqr(par.getFirst());
                if (d < mejorD) {
                    mejorD = d;
                    mejor = par;
                }
            }
        }

        // ---- 2) RANDOM SPREAD: anillo k = 0..radio; se para en el primero con algun hallazgo.
        List<java.util.Map.Entry<StructurePlacement, LinkedHashSet<Holder<Structure>>>> lista = new ArrayList<>();
        for (var entrada : mapa.entrySet()) {
            if (entrada.getKey() instanceof RandomSpreadStructurePlacement) {
                lista.add(entrada);
            }
        }
        if (!lista.isEmpty()) {
            int cx = SectionPos.blockToSectionCoord(origen.getX());
            int cz = SectionPos.blockToSectionCoord(origen.getZ());
            AtomicBoolean abortado = new AtomicBoolean(false);
            for (int k = 0; k <= radio; k++) {
                boolean hubo = false;
                for (var entrada : lista) {
                    RandomSpreadStructurePlacement rp = (RandomSpreadStructurePlacement) entrada.getKey();
                    List<Candidato> validos = candidatosAnillo(ctx, rp, entrada.getValue(), cx, cz, k, abortado);
                    if (abortado.get()) {
                        return Busqueda.noSoportado();
                    }
                    Pair<BlockPos, Holder<Structure>> par = verificar(gestor, validos);
                    if (par != null) {
                        hubo = true;
                        double d = origen.distSqr(par.getFirst());
                        if (d < mejorD) {
                            mejorD = d;
                            mejor = par;
                        }
                    }
                }
                if (hubo) {
                    return Busqueda.de(mejor);
                }
            }
        }
        return Busqueda.de(mejor);
    }

    /**
     * Candidatos de un anillo para UNA colocacion RandomSpread, evaluados en paralelo pero
     * devueltos en el ORDEN EXACTO de vanilla (x exterior, z interior, solo el borde). (o_-)
     */
    private static List<Candidato> candidatosAnillo(Contexto ctx, RandomSpreadStructurePlacement rp,
                                                    Set<Holder<Structure>> estructuras, int cx, int cz,
                                                    int k, AtomicBoolean abortado) {
        int[][] celdas = celdasAnillo(k);
        int separacion = rp.spacing();
        List<Candidato> validos;
        try {
            // parallel + collect: conserva el orden de encuentro (Arrays.stream es ordenado). (o_-)
            validos = java.util.Arrays.stream(celdas).parallel()
                    .map(c -> evaluarCelda(ctx, rp, estructuras, cx + separacion * c[0], cz + separacion * c[1], abortado))
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        } catch (Throwable t) {
            abortado.set(true);
            return List.of();
        }
        return validos;
    }

    /** Prueba pura de UNA celda del anillo (sin mundo). Null si no puede existir. (o_-) */
    private static Candidato evaluarCelda(Contexto ctx, RandomSpreadStructurePlacement rp,
                                          Set<Holder<Structure>> estructuras, int chunkX, int chunkZ,
                                          AtomicBoolean abortado) {
        try {
            ChunkPos cp = rp.getPotentialStructureChunk(ctx.semilla, chunkX, chunkZ);
            if (!rp.applyAdditionalChunkRestrictions(cp.x, cp.z, ctx.semilla)) {
                return null;
            }
            for (Holder<Structure> h : estructuras) {
                if (puedeExistir(ctx, h.value(), cp)) {
                    return new Candidato(cp, rp, h);
                }
            }
            return null;
        } catch (Throwable t) {
            abortado.set(true);
            return null;
        }
    }

    private static Pair<BlockPos, Holder<Structure>> buscarEnConcentrica(Contexto ctx, StructureManager gestor,
                                                                        ConcentricRingsStructurePlacement conc,
                                                                        Set<Holder<Structure>> estructuras,
                                                                        List<ChunkPos> anillos, BlockPos origen,
                                                                        AtomicBoolean abortado) {
        record Hit(ChunkPos cp, Holder<Structure> h, double d, int orden) {
        }
        List<Hit> hits;
        try {
            hits = java.util.stream.IntStream.range(0, anillos.size()).parallel()
                    .mapToObj(i -> {
                        ChunkPos cp = anillos.get(i);
                        if (!conc.applyAdditionalChunkRestrictions(cp.x, cp.z, ctx.semilla)) {
                            return null;
                        }
                        double d = BlockPos.containing(SectionPos.sectionToBlockCoord(cp.x, 8), 32,
                                SectionPos.sectionToBlockCoord(cp.z, 8)).distSqr(origen);
                        for (Holder<Structure> h : estructuras) {
                            if (puedeExistir(ctx, h.value(), cp)) {
                                return new Hit(cp, h, d, i);
                            }
                        }
                        return null;
                    })
                    .filter(Objects::nonNull)
                    .collect(Collectors.toList());
        } catch (Throwable t) {
            abortado.set(true);
            return null;
        }
        if (hits.isEmpty()) {
            return null;
        }
        hits.sort((a, b) -> a.d != b.d ? Double.compare(a.d, b.d) : Integer.compare(a.orden, b.orden));
        List<Candidato> candidatos = new ArrayList<>(hits.size());
        for (Hit hit : hits) {
            candidatos.add(new Candidato(hit.cp, conc, hit.h));
        }
        return verificar(gestor, candidatos);
    }

    /** Verifica en orden (hilo del servidor) contra el almacen: nunca genera un chunk. (o_-) */
    private static Pair<BlockPos, Holder<Structure>> verificar(StructureManager gestor, List<Candidato> validos) {
        for (Candidato c : validos) {
            StructureCheckResult r = gestor.checkStructurePresence(c.chunk, c.estructura.value(), c.placement, false);
            if (r != StructureCheckResult.START_NOT_PRESENT) {
                return Pair.of(c.placement.getLocatePos(c.chunk), c.estructura);
            }
        }
        return null;
    }

    /** La prueba pura de vanilla (`StructureCheck.canCreateStructure`): no toca el mundo. (o_-) */
    private static boolean puedeExistir(Contexto ctx, Structure estructura, ChunkPos cp) {
        return estructura.findValidGenerationPoint(new Structure.GenerationContext(
                ctx.registro, ctx.generador, ctx.biomaFuente, ctx.randomState, ctx.plantillas,
                ctx.semilla, cp, ctx.altura, estructura.biomes()::contains)).isPresent();
    }

    /**
     * [DELTA] BRUJULA (2026-12-19) Las celdas del anillo k con el ORDEN de vanilla: `j` (x) de
     * -k a k por fuera, `i` (z) de -k a k por dentro, solo el borde. k=0 => 1 celda; k>0 => 8k.
     * Funcion pura (el gate la compara con el bucle de `ChunkGenerator.getNearestGeneratedStructure`).
     */
    public static int[][] celdasAnillo(int k) {
        int n = k == 0 ? 1 : 8 * k;
        int[][] out = new int[n][2];
        int idx = 0;
        for (int j = -k; j <= k; j++) {
            boolean bordeJ = j == -k || j == k;
            for (int i = -k; i <= k; i++) {
                boolean bordeI = i == -k || i == k;
                if (bordeJ || bordeI) {
                    out[idx][0] = j;
                    out[idx][1] = i;
                    idx++;
                }
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ bioma

    /**
     * [DELTA] BRUJULA (2026-12-19) Busca el bioma mas cercano en la espiral de vanilla, repartiendo
     * cada anillo en paralelo. Mismo orden de encuentro => mismo resultado que vanilla. (o_-)
     */
    public static BusquedaBioma buscarBioma(ServerLevel nivel, Predicate<Holder<Biome>> filtro,
                                            BlockPos origen, int radio, int pasoH, int pasoV) {
        if (!ACTIVA || nivel == null || filtro == null || origen == null || pasoH <= 0 || radio < 0) {
            return BusquedaBioma.noSoportado();
        }
        try {
            return buscarBiomaInterno(nivel, filtro, origen, radio, pasoH, Math.max(1, pasoV));
        } catch (Throwable t) {
            return BusquedaBioma.noSoportado();
        }
    }

    private static BusquedaBioma buscarBiomaInterno(ServerLevel nivel, Predicate<Holder<Biome>> filtro,
                                                    BlockPos origen, int radio, int pasoH, int pasoV) {
        ServerChunkCache fuente = nivel.getChunkSource();
        BiomeSource bs = fuente.getGenerator().getBiomeSource();
        if (!(bs instanceof MultiNoiseBiomeSource)) {
            return BusquedaBioma.noSoportado();      // fuente de biomas de un mod: vanilla decide
        }
        Set<Holder<Biome>> conjunto = bs.possibleBiomes().stream().filter(filtro).collect(Collectors.toUnmodifiableSet());
        if (conjunto.isEmpty()) {
            return BusquedaBioma.de(null);
        }
        Climate.Sampler sampler = fuente.randomState().sampler();
        int[] ys = Mth.outFromOrigin(origen.getY(), nivel.getMinBuildHeight() + 1, nivel.getMaxBuildHeight(), pasoV).toArray();
        int pasos = Math.floorDiv(radio, pasoH);
        List<List<int[]>> anillos = anillosDeEspiral(pasos);

        for (List<int[]> anillo : anillos) {
            if (anillo.isEmpty()) {
                continue;
            }
            try {
                // ordered() + findFirst(): la PRIMERA coincidencia en el orden de la espiral. (o_-)
                Pair<BlockPos, Holder<Biome>> par = anillo.parallelStream()
                        .map(p -> columna(bs, conjunto, sampler, origen, p[0] * pasoH, p[1] * pasoH, ys))
                        .filter(Objects::nonNull)
                        .findFirst()
                        .orElse(null);
                if (par != null) {
                    return BusquedaBioma.de(par);
                }
            } catch (Throwable t) {
                return BusquedaBioma.noSoportado();
            }
        }
        return BusquedaBioma.de(null);
    }

    /** Una columna de la espiral: el primer y de `ys` con el bioma pedido. (o_-) */
    private static Pair<BlockPos, Holder<Biome>> columna(BiomeSource bs, Set<Holder<Biome>> conjunto,
                                                         Climate.Sampler sampler, BlockPos origen,
                                                         int dx, int dz, int[] ys) {
        int x = origen.getX() + dx;
        int z = origen.getZ() + dz;
        int qx = QuartPos.fromBlock(x);
        int qz = QuartPos.fromBlock(z);
        for (int y : ys) {
            int qy = QuartPos.fromBlock(y);
            Holder<Biome> h = bs.getNoiseBiome(qx, qy, qz, sampler);
            if (conjunto.contains(h)) {
                return Pair.of(new BlockPos(x, y, z), h);
            }
        }
        return null;
    }

    /**
     * [DELTA] BRUJULA (2026-12-19) La espiral de vanilla (`BlockPos.spiralAround` con EAST y SOUTH)
     * agrupada por anillos de Chebyshev crecientes, CONSERVANDO el orden de encuentro dentro de
     * cada anillo. Funcion pura; el gate verifica que agrupada da el mismo recorrido. (o_-)
     */
    public static List<List<int[]>> anillosDeEspiral(int pasos) {
        List<List<int[]>> anillos = new ArrayList<>(pasos + 1);
        for (int r = 0; r <= pasos; r++) {
            anillos.add(new ArrayList<>());
        }
        for (BlockPos.MutableBlockPos mp : BlockPos.spiralAround(BlockPos.ZERO, pasos, Direction.EAST, Direction.SOUTH)) {
            int x = mp.getX();
            int z = mp.getZ();
            int r = Math.max(Math.abs(x), Math.abs(z));
            if (r <= pasos) {
                anillos.get(r).add(new int[]{x, z});
            }
        }
        return anillos;
    }
}
