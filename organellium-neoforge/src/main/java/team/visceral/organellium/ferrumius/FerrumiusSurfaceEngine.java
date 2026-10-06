// [DELTA] Ferrumius (2026-10-06) - Module: ferrumius
package team.visceral.organellium.ferrumius;

import com.mojang.serialization.JsonOps;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.BlockColumn;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Map;

/**
 * [DELTA] G2: integracion REAL de Ferrumius con {@code SurfaceSystem.buildSurface}.
 *
 * <p>Division con vanilla (regla #17: reemplazar solo donde gana): este engine
 * reemplaza el ESCANEO + EVALUACION de buildSurface y LLAMA a las extensiones
 * originales de vanilla ({@code erodedBadlandsExtension} /
 * {@code frozenOceanExtension}, via @Shadow del mixin) con un {@link BlockColumn}
 * identico al anonimo de vanilla (bounds + markPosForPostprocessing para
 * fluidos). Si algo falla -> false -> vanilla corre completo (kill-switch).</p>
 *
 * <p>Paridad por construccion contra SurfaceSystem.java:106-176: orden por
 * columna (eroded -> writes -> frozen), bioma de extensiones en
 * {@code y = flag ? 0 : k1}, roles del escaneo y
 * {@code isStone = !air && fluid.empty}.</p>
 */
public final class FerrumiusSurfaceEngine {
    private static final Logger LOGGER = LoggerFactory.getLogger("Ferrumius/SurfaceEngine");

    // Roles de ENTRADA (chunk_data): ids de rol; los ids de SALIDA (out[]) son
    // los block_defs densos de Rust (espacios distintos e independientes).
    private static final int ROLE_DEFAULT = 0;
    private static final int ROLE_AIR = 1;
    private static final int ROLE_FLUID = 2;
    private static final int ROLE_OTHER = 3;

    private static final int COLS = 256;
    private static final int CHUNK_ELEMENTS = 16 * 16 * 384;

    private FerrumiusSurfaceEngine() {
    }

    /** Acceso a lo que solo el mixin (SurfaceSystem) puede dar. */
    public interface SurfaceAccess {
        int surfaceDepth(int x, int z);

        double surfaceSecondary(int x, int z);

        BlockState defaultBlock();

        void erodedBadlands(BlockColumn column, int x, int z, int k1, LevelHeightAccessor height);

        void frozenOcean(int minSurfaceLevel, Biome biome, BlockColumn column,
                         BlockPos.MutableBlockPos tmp, int x, int z, int k1);
    }

    // --- memo de compilacion: una regla + un RandomState por proceso ---
    private static volatile CompiledRules compiled;
    private static final Object COMPILE_LOCK = new Object();

    private static final class CompiledRules {
        final SurfaceRules.RuleSource source;
        final RandomState randomState;
        final long handle;
        final BlockState[] blockTable;
        final NormalNoise[] noises;
        final ResourceLocation[] gradients;
        final boolean valid;

        CompiledRules(SurfaceRules.RuleSource source, RandomState randomState, long handle,
                      BlockState[] blockTable, NormalNoise[] noises, ResourceLocation[] gradients,
                      boolean valid) {
            this.source = source;
            this.randomState = randomState;
            this.handle = handle;
            this.blockTable = blockTable;
            this.noises = noises;
            this.gradients = gradients;
            this.valid = valid;
        }
    }

    /** Scratch por thread (con motor ON buildSurface corre en varios workers). */
    private static final class Scratch {
        final ByteBuffer columns = ByteBuffer.allocateDirect(COLS * 24).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer heights = ByteBuffer.allocateDirect(COLS * 2).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer noiseBuf = ByteBuffer.allocateDirect(16 * COLS * 8).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer chunkRoles = ByteBuffer.allocateDirect(CHUNK_ELEMENTS).order(ByteOrder.LITTLE_ENDIAN);
        final ByteBuffer flags = ByteBuffer.allocateDirect(256).order(ByteOrder.LITTLE_ENDIAN);
        final byte[] out = new byte[CHUNK_ELEMENTS];
        final BlockPos.MutableBlockPos writePos = new BlockPos.MutableBlockPos();
        final BlockPos.MutableBlockPos biomePos = new BlockPos.MutableBlockPos();
    }

    private static final ThreadLocal<Scratch> SCRATCH = ThreadLocal.withInitial(Scratch::new);

    /**
     * Evalua las reglas con Rust y aplica el resultado al chunk.
     *
     * @return true si el chunk quedo procesado (el caller cancela vanilla);
     *         false -> vanilla debe correr (fallo, disabled o sin native).
     */
    public static boolean evaluateAndApply(
        SurfaceAccess access,
        RandomState randomState,
        BiomeManager biomeManager,
        Registry<Biome> biomeRegistry,
        boolean biomeAtZero,
        ChunkAccess chunk,
        NoiseChunk noiseChunk,
        SurfaceRules.RuleSource ruleSource
    ) {
        CompiledRules c = compiledFor(ruleSource, randomState, biomeRegistry);
        if (!c.valid) {
            return false;
        }
        Scratch s = SCRATCH.get();
        try {
            int minBlockX = chunk.getPos().getMinBlockX();
            int minBlockZ = chunk.getPos().getMinBlockZ();

            // -------------------------------------------------------
            // 1. Inputs por columna (Context.updateXZ vanilla, ref-src:310-334)
            // -------------------------------------------------------
            ByteBuffer cols = s.columns;
            ByteBuffer hts = s.heights;
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = x + z * 16;
                    int absX = minBlockX + x;
                    int absZ = minBlockZ + z;
                    int surfDepth = access.surfaceDepth(absX, absZ);
                    int heightWg = chunk.getHeight(Heightmap.Types.WORLD_SURFACE_WG, x, z);
                    int off = idx * 24;
                    cols.putInt(off, surfDepth);
                    cols.putInt(off + 4, minSurfaceLevel(absX, absZ, surfDepth, noiseChunk));
                    cols.putShort(off + 8, (short) 0);          // biome_id: upcall
                    cols.putShort(off + 10, (short) heightWg);  // height_wg RAW (Rust anade +1)
                    cols.put(off + 12, (byte) 0);               // temperature: upcall
                    cols.put(off + 13, (byte) 0);
                    cols.put(off + 14, (byte) 0);
                    cols.put(off + 15, (byte) 0);
                    cols.putDouble(off + 16, access.surfaceSecondary(absX, absZ));
                    hts.putShort(idx * 2, (short) heightWg);
                }
            }

            // -------------------------------------------------------
            // 2. Noise por columna (NoiseThreshold vanilla: y=0.0 - ref-src:527)
            // -------------------------------------------------------
            ByteBuffer nb = s.noiseBuf;
            for (int i = 0; i < c.noises.length; i++) {
                NormalNoise n = c.noises[i];
                int base = i * COLS;
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        nb.putDouble((base + x + z * 16) * 8, n.getValue(x, 0.0, z));
                    }
                }
            }

            // -------------------------------------------------------
            // 3. Roles por posicion (chunk_data + flags de roles)
            //
            //    G2-opt (perfil 2026-10-06: PalettedContainer.get era ~50% del
            //    tiempo del engine): solo el RANGO que Rust escanea (de
            //    minBuild hasta min(heightmap+1, 319) - la misma cota que
            //    evaluate_chunk_batch) y lectura por SECCION con fast-path
            //    hasOnlyAir. Seccion null -> fallback getBlockState (vanilla
            //    exacto). Fuera del rango el scratch queda con basura que
            //    Rust NUNCA lee (sus bounds salen del heightmap).
            // -------------------------------------------------------
            ByteBuffer roles = s.chunkRoles;
            BlockState defaultBlock = access.defaultBlock();
            BlockPos.MutableBlockPos mut = s.writePos;
            LevelChunkSection[] sections = chunk.getSections();
            int minBuild = chunk.getMinBuildHeight();
            int maxBuild = chunk.getMaxBuildHeight();
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int idx = x + z * 16;
                    int heightWg = hts.getShort(idx * 2);           // RAW (loop 1)
                    int top = Math.min(heightWg + 1, 319);          // cota de Rust
                    int topRel = top - minBuild;
                    int lastSecIdx = -1;
                    LevelChunkSection lastSec = null;
                    for (int yRel = 0; yRel <= topRel; yRel++) {
                        int secIdx = yRel >> 4;
                        if (secIdx != lastSecIdx) {
                            lastSecIdx = secIdx;
                            lastSec = sections[secIdx];
                        }
                        int role;
                        if (lastSec != null && lastSec.hasOnlyAir()) {
                            role = ROLE_AIR;
                        } else {
                            BlockState st = lastSec != null
                                ? lastSec.getBlockState(x, yRel & 15, z)
                                : chunk.getBlockState(mut.set(minBlockX + x, minBuild + yRel, minBlockZ + z));
                            if (st == defaultBlock) {
                                role = ROLE_DEFAULT;
                            } else if (st.isAir()) {
                                role = ROLE_AIR;
                            } else if (!st.getFluidState().isEmpty()) {
                                role = ROLE_FLUID;
                            } else {
                                role = ROLE_OTHER;
                            }
                        }
                        roles.put(yRel * 256 + idx, (byte) role);
                    }
                }
            }
            ByteBuffer fl = s.flags;
            fl.put(ROLE_DEFAULT, (byte) FerrumiusFFM.FLAG_DEFAULT);
            fl.put(ROLE_AIR, (byte) FerrumiusFFM.FLAG_AIR);
            fl.put(ROLE_FLUID, (byte) (FerrumiusFFM.FLAG_FLUID | FerrumiusFFM.FLAG_DEFAULT));
            fl.put(ROLE_OTHER, (byte) 0);

            // -------------------------------------------------------
            // 4. Upcalls LazyY en ESTE thread (biome/temperature/gradiente
            //    por posicion - espejo de Context.updateY, ref-src:318-320)
            // -------------------------------------------------------
            BlockPos.MutableBlockPos providerPos = new BlockPos.MutableBlockPos();
            FerrumiusFFM.setSurfaceContextProvider(new FerrumiusFFM.SurfaceContextProvider() {
                @Override
                public long columnContext(int x, int y, int z) {
                    Biome b = biomeManager.getBiome(providerPos.set(x, y, z)).value();
                    int id = biomeRegistry.getId(b);
                    boolean cold = b.coldEnoughToSnow(providerPos);
                    return (id & 0xFFFFL) | ((cold ? 1L : 0L) << 16);
                }

                @Override
                public float gradientRandom(int x, int y, int z, int gradientId) {
                    if (gradientId < 0 || gradientId >= c.gradients.length) {
                        return 1.0f;
                    }
                    PositionalRandomFactory f =
                        randomState.getOrCreateRandomFactory(c.gradients[gradientId]);
                    return f.at(x, y, z).nextFloat();
                }
            });

            int matched;
            try {
                matched = FerrumiusFFM.evaluateChunkBatchWithUpcalls(
                    c.handle, minBlockX, minBlockZ,
                    cols, c.noises.length > 0 ? nb : null, c.noises.length,
                    hts, roles, fl, s.out);
            } finally {
                FerrumiusFFM.setSurfaceContextProvider(null);
            }
            if (matched < 0) {
                return false;
            }

            // -------------------------------------------------------
            // 5. Apply por columna en orden vanilla: eroded -> writes -> frozen
            //    (column-local: el orden entre columnas no importa; DENTRO de
            //     una columna es el orden de vanilla 113/149/158)
            // -------------------------------------------------------
            BlockColumn column = makeColumn(chunk, mut);
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    int absX = minBlockX + x;
                    int absZ = minBlockZ + z;
                    int idx = x + z * 16;
                    int k1 = hts.getShort(idx * 2) + 1;   // heights cacheados en el loop 1

                    // ref-src:112 - bioma de extensiones en y = flag ? 0 : k1
                    Holder<Biome> holder = biomeManager.getBiome(
                        s.biomePos.set(absX, biomeAtZero ? 0 : k1, absZ));
                    if (holder.is(Biomes.ERODED_BADLANDS)) {
                        access.erodedBadlands(column, absX, absZ, k1,
                            chunk.getHeightAccessorForGeneration());
                    }

                    // writes (ref-src:124-156): out[] por posicion descendente
                    for (int y = maxBuild - 1; y >= minBuild; y--) {
                        int id = s.out[(y - minBuild) * COLS + x + z * 16] & 0xFF;
                        if (id == 0xFF) {
                            continue;
                        }
                        BlockState state = c.blockTable[id];
                        if (state == null) {
                            return false; // imposible (validado en compile)
                        }
                        // BlockColumn.setBlock de vanilla (lineas 87-95):
                        // bounds sobre getHeightAccessorForGeneration + fluid postprocess
                        mut.set(absX, y, absZ);
                        if (y >= minBuild && y < maxBuild) {
                            chunk.setBlockState(mut, state, false);
                            if (!state.getFluidState().isEmpty()) {
                                chunk.markPosForPostprocessing(mut);
                            }
                        }
                    }

                    // ref-src:158 - frozen ocean
                    if (holder.is(Biomes.FROZEN_OCEAN) || holder.is(Biomes.DEEP_FROZEN_OCEAN)) {
                        access.frozenOcean(
                            minSurfaceLevel(absX, absZ,
                                access.surfaceDepth(absX, absZ), noiseChunk),
                            holder.value(), column, s.biomePos, absX, absZ, k1);
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            LOGGER.error("[Ferrumius] engine fallo -> vanilla corre esta vez", t);
            return false;
        }
    }

    /**
     * Context.getMinSurfaceLevel de vanilla (ref-src:344-372): bilineal de los
     * 4 preliminarySurfaceLevel de la celda de 16 + surfaceDepth - 8. Sin cache
     * (la cache solo memoiza; el valor es identico).
     */
    private static int minSurfaceLevel(int blockX, int blockZ, int surfaceDepth, NoiseChunk noiseChunk) {
        int cellX = blockX >> 4;
        int cellZ = blockZ >> 4;
        float fx = (float) (blockX & 15) / 16.0F;
        float fz = (float) (blockZ & 15) / 16.0F;
        double p00 = noiseChunk.preliminarySurfaceLevel(cellX << 4, cellZ << 4);
        double p10 = noiseChunk.preliminarySurfaceLevel((cellX + 1) << 4, cellZ << 4);
        double p01 = noiseChunk.preliminarySurfaceLevel(cellX << 4, (cellZ + 1) << 4);
        double p11 = noiseChunk.preliminarySurfaceLevel((cellX + 1) << 4, (cellZ + 1) << 4);
        int l = Mth.floor(Mth.lerp2(fx, fz, p00, p10, p01, p11));
        return l + surfaceDepth - 8;
    }

    /** El BlockColumn anonimo de vanilla (lineas 80-101) sobre el chunk. */
    private static BlockColumn makeColumn(ChunkAccess chunk, BlockPos.MutableBlockPos mut) {
        return new BlockColumn() {
            @Override
            public BlockState getBlock(int y) {
                return chunk.getBlockState(mut.setY(y));
            }

            @Override
            public void setBlock(int y, BlockState state) {
                LevelHeightAccessor accessor = chunk.getHeightAccessorForGeneration();
                if (y >= accessor.getMinBuildHeight() && y < accessor.getMaxBuildHeight()) {
                    chunk.setBlockState(mut.setY(y), state, false);
                    if (!state.getFluidState().isEmpty()) {
                        chunk.markPosForPostprocessing(mut);
                    }
                }
            }
        };
    }

    /** Compila (una vez) y valida tablas; cualquier fallo -> invalido cacheado. */
    private static CompiledRules compiledFor(SurfaceRules.RuleSource ruleSource,
                                             RandomState randomState,
                                             Registry<Biome> biomeRegistry) {
        CompiledRules c = compiled;
        if (c != null && c.source == ruleSource && c.randomState == randomState) {
            return c;
        }
        synchronized (COMPILE_LOCK) {
            c = compiled;
            if (c != null && c.source == ruleSource && c.randomState == randomState) {
                return c;
            }
            c = compile(ruleSource, randomState, biomeRegistry);
            compiled = c;
            return c;
        }
    }

    private static CompiledRules compile(SurfaceRules.RuleSource ruleSource,
                                         RandomState randomState,
                                         Registry<Biome> biomeRegistry) {
        // 1. RuleSource -> JSON (codec vanilla: forma datapack, igual que parseo Fase 1)
        String json;
        try {
            json = SurfaceRules.RuleSource.CODEC
                .encodeStart(JsonOps.INSTANCE, ruleSource)
                .resultOrPartial(err -> LOGGER.error("[Ferrumius] encode RuleSource: {}", err))
                .map(Object::toString)
                .orElse(null);
        } catch (Throwable t) {
            json = null;
        }
        if (json == null) {
            LOGGER.warn("[Ferrumius] no se pudo serializar la regla -> vanilla");
            return invalid(ruleSource, randomState);
        }

        // 2. Mapa de biomas (nombre -> registry id de MC). Sin mapa FALLO CERRADO:
        // el upcall devuelve ids de MC y con ids internos las condiciones biome
        // nunca matchearian (terreno silenciosamente malo).
        String biomeMap;
        try {
            StringBuilder sb = new StringBuilder("{");
            boolean first = true;
            for (Map.Entry<ResourceKey<Biome>, Biome> e : biomeRegistry.entrySet()) {
                int numeric = biomeRegistry.getId(e.getValue());
                if (numeric < 0) {
                    continue;
                }
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append('"').append(e.getKey().location()).append("\":").append(numeric);
            }
            sb.append('}');
            biomeMap = sb.toString();
        } catch (Throwable t) {
            LOGGER.error("[Ferrumius] no se pudo construir el mapa de biomas", t);
            return invalid(ruleSource, randomState);
        }

        // 3. Compilar en Rust
        long handle = FerrumiusFFM.compileRules(json, biomeMap);
        if (handle == 0) {
            LOGGER.warn("[Ferrumius] compile_rules rechazo la regla -> vanilla (Fase 1 parse o bioma ausente)");
            return invalid(ruleSource, randomState);
        }

        try {
            // 4. Tabla de bloques (name + Properties -> BlockState via el
            //    codec compound de vanilla: {"Name":..., "Properties": {...}})
            int blockTotal = FerrumiusFFM.blockCount(handle);
            BlockState[] table = new BlockState[blockTotal];
            for (int i = 0; i < blockTotal; i++) {
                String name = FerrumiusFFM.blockName(handle, i);
                String props = FerrumiusFFM.blockProps(handle, i);
                if (name == null) {
                    throw new IllegalStateException("block_name_at(" + i + ") = null");
                }
                table[i] = decodeBlockState(name, props);
            }

            // 5. Noises (RandomState.getOrCreateNoise - ref-src:518)
            int noiseTotal = FerrumiusFFM.noiseCount(handle);
            NormalNoise[] noises = new NormalNoise[noiseTotal];
            for (int i = 0; i < noiseTotal; i++) {
                String nn = FerrumiusFFM.noiseName(handle, i);
                if (nn == null) {
                    throw new IllegalStateException("noise_name_at(" + i + ") = null");
                }
                noises[i] = randomState.getOrCreateNoise(
                    ResourceKey.create(Registries.NOISE, ResourceLocation.parse(nn)));
            }

            // 6. Gradientes (RandomState.getOrCreateRandomFactory - ref-src:747)
            int gradTotal = FerrumiusFFM.gradientCount(handle);
            ResourceLocation[] grads = new ResourceLocation[gradTotal];
            for (int i = 0; i < gradTotal; i++) {
                String gn = FerrumiusFFM.gradientName(handle, i);
                if (gn == null) {
                    throw new IllegalStateException("gradient_name_at(" + i + ") = null");
                }
                grads[i] = ResourceLocation.parse(gn);
            }

            LOGGER.info("[Ferrumius] regla compilada: {} bloques, {} noises, {} gradientes",
                blockTotal, noiseTotal, gradTotal);
            return new CompiledRules(ruleSource, randomState, handle, table, noises, grads, true);
        } catch (Throwable t) {
            LOGGER.error("[Ferrumius] tablas invalidas -> vanilla", t);
            FerrumiusFFM.freeCompiledRules(handle);
            return invalid(ruleSource, randomState);
        }
    }

    /**
     * name + {@code k=v,k=v} -> BlockState via {@link BlockState#CODEC}
     * (compound {"Name","Properties"} de vanilla). Cualquier valor invalido
     * lanza y compile() cae a vanilla (fail closed).
     */
    private static BlockState decodeBlockState(String name, String props) {
        com.google.gson.JsonObject o = new com.google.gson.JsonObject();
        o.addProperty("Name", name);
        if (props != null && !props.isEmpty()) {
            com.google.gson.JsonObject p = new com.google.gson.JsonObject();
            for (String kv : props.split(",")) {
                int eq = kv.indexOf('=');
                if (eq <= 0) {
                    throw new IllegalStateException("prop malformada: " + kv);
                }
                p.addProperty(kv.substring(0, eq), kv.substring(eq + 1));
            }
            o.add("Properties", p);
        }
        return BlockState.CODEC.parse(JsonOps.INSTANCE, o)
            .resultOrPartial(err -> {
                throw new IllegalStateException("BlockState invalido (" + err + "): " + o);
            })
            .orElseThrow(() -> new IllegalStateException("BlockState invalido: " + o));
    }

    private static CompiledRules invalid(SurfaceRules.RuleSource ruleSource, RandomState randomState) {
        return new CompiledRules(ruleSource, randomState, 0, null, null, null, false);
    }
}
