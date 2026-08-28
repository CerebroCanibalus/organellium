// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server.fastnoise;

import java.lang.reflect.Field;
import net.minecraft.core.Registry;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import net.minecraft.world.level.chunk.PalettedContainer;

/**
 * W3.10: Self-test del bypass FastNoise-style en MC 1.21.1 Mojang.
 *
 * <p>Crea un {@link LevelChunkSection} real, lo envuelve en
 * {@link OrganelliumFastChunkSection}, escribe varios bloques via fast path,
 * lee via API vanilla, recalcula counts y verifica paridad con la paleta real.
 *
 * <p>Si este test falla, el bypass ESTÁ ROTO — hay que revertir ANTES de hacer A/B.
 */
public final class OrganelliumFastNoiseSelfTest_W3_10 {
    private static final Logger LOGGER = LogUtilsCompat.getLogger();

    // Reflection cached fields (módulo system workaround).
    private static final Field LEVEL_CHUNK_SECTION_STATES_FIELD;
    private static final Field LEVEL_CHUNK_SECTION_NON_EMPTY_FIELD;
    private static final Field PALETTED_CONTAINER_DATA_FIELD;

    static {
        try {
            LEVEL_CHUNK_SECTION_STATES_FIELD = LevelChunkSection.class.getDeclaredField("states");
            LEVEL_CHUNK_SECTION_STATES_FIELD.setAccessible(true);
            LEVEL_CHUNK_SECTION_NON_EMPTY_FIELD = LevelChunkSection.class.getDeclaredField("nonEmptyBlockCount");
            LEVEL_CHUNK_SECTION_NON_EMPTY_FIELD.setAccessible(true);
            PALETTED_CONTAINER_DATA_FIELD = PalettedContainer.class.getDeclaredField("data");
            PALETTED_CONTAINER_DATA_FIELD.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new RuntimeException("OrganelliumFastNoiseSelfTest: cannot init reflection cache", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer<BlockState> getStatesContainer(LevelChunkSection section) {
        try {
            return (PalettedContainer<BlockState>) LEVEL_CHUNK_SECTION_STATES_FIELD.get(section);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read LevelChunkSection.states", e);
        }
    }

    @SuppressWarnings("unchecked")
    private static PalettedContainer.Data<BlockState> getData(PalettedContainer<BlockState> container) {
        try {
            return (PalettedContainer.Data<BlockState>) PALETTED_CONTAINER_DATA_FIELD.get(container);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read PalettedContainer.data", e);
        }
    }

    private static short getNonEmptyBlockCount(LevelChunkSection section) {
        try {
            return LEVEL_CHUNK_SECTION_NON_EMPTY_FIELD.getShort(section);
        } catch (IllegalAccessException e) {
            throw new RuntimeException("Cannot read LevelChunkSection.nonEmptyBlockCount", e);
        }
    }

    private OrganelliumFastNoiseSelfTest_W3_10() {}

    public static void runOnce(net.minecraft.server.MinecraftServer server) {
        if (server == null) {
            throw new IllegalStateException("FastNoise self-test requiere MinecraftServer != null.");
        }
        Registry<net.minecraft.world.level.biome.Biome> biomeRegistry = server.registryAccess()
                .registryOrThrow(net.minecraft.core.registries.Registries.BIOME);

        LevelChunkSection section = new LevelChunkSection(biomeRegistry);

        // Wrap con OrganelliumFastChunkSection.
        OrganelliumFastChunkSection fast = new OrganelliumFastChunkSection(section);

        // Setear bloques distintos via fast path.
        fast.setBlockState(0, 0, 0, Blocks.STONE.defaultBlockState());
        fast.setBlockState(5, 10, 5, Blocks.DIRT.defaultBlockState());
        fast.setBlockState(15, 15, 15, Blocks.GRASS_BLOCK.defaultBlockState());
        fast.setBlockState(7, 7, 7, Blocks.STONE.defaultBlockState()); // repeat

        // Llamar recalculateCounts (esto también es lo que se hace al final del fill).
        fast.recalculateCounts();

        // Leer via API vanilla.
        BlockState b0 = section.getBlockState(0, 0, 0);
        BlockState b1 = section.getBlockState(5, 10, 5);
        BlockState b2 = section.getBlockState(15, 15, 15);
        BlockState b3 = section.getBlockState(7, 7, 7);

        if (b0.getBlock() != Blocks.STONE) {
            throw new AssertionError("FastNoise self-test FAIL: (0,0,0) esperaba STONE, leyo " + b0);
        }
        if (b1.getBlock() != Blocks.DIRT) {
            throw new AssertionError("FastNoise self-test FAIL: (5,10,5) esperaba DIRT, leyo " + b1);
        }
        if (b2.getBlock() != Blocks.GRASS_BLOCK) {
            throw new AssertionError("FastNoise self-test FAIL: (15,15,15) esperaba GRASS_BLOCK, leyo " + b2);
        }
        if (b3.getBlock() != Blocks.STONE) {
            throw new AssertionError("FastNoise self-test FAIL: (7,7,7) esperaba STONE, leyo " + b3);
        }

        // Verificar que la palette tiene exactamente 4 estados unicos: AIR + STONE + DIRT + GRASS_BLOCK.
        PalettedContainer<BlockState> container = getStatesContainer(section);
        PalettedContainer.Data<BlockState> data = getData(container);
        int paletteSize = data.palette().getSize();

        if (paletteSize != 4) {
            throw new AssertionError("FastNoise self-test FAIL: paleta esperaba size=4 (AIR+STONE+DIRT+GRASS), leyo size=" + paletteSize);
        }

        // Verificar counts via reflection (module system workaround).
        short nonEmpty = getNonEmptyBlockCount(section);
        if (nonEmpty < 4) {
            throw new AssertionError("FastNoise self-test FAIL: nonEmptyBlockCount esperaba >=4, leyo " + nonEmpty);
        }

        LOGGER.info("[W3.10 FastNoiseSelfTest] PASS — paleta size={}, nonEmpty={}, reads correctos.", paletteSize, nonEmpty);
    }

    // Helper: SLF4J logger via LogUtils (compatible con MC).
    private static final class LogUtilsCompat {
        static org.slf4j.Logger getLogger() {
            return LoggerFactory.getLogger("Organellium-FastNoiseSelfTest");
        }
    }
}
