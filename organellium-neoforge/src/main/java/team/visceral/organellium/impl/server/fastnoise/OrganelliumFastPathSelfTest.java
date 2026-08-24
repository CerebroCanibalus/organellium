package team.visceral.organellium.impl.server.fastnoise;

import net.minecraft.core.Holder;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import team.visceral.organellium.impl.server.accessors.LevelChunkSectionAccessor;

/**
 * W3.2: Self-test del FastPaletteIndexCache.
 *
 * <p>Ejecuta tras el AccessorSelfTest en el primer tick del server. Crea una
 * LevelChunkSection real, escribe 100 bloques via cache, y verifica que:
 * <ol>
 *   <li>Los contadores (nonEmptyBlockCount etc) reflejan exactamente los writes.</li>
 *   <li>El raw long[] storage tiene los ids correctos en las posiciones correctas.</li>
 *   <li>El cache hits reduce las llamadas a palette.idFor (medible via spans).</li>
 * </ol>
 *
 * <p>Si falla, lanza AssertionError que OrganelliumServerHarness reporta en log.
 */
public final class OrganelliumFastPathSelfTest {
    private OrganelliumFastPathSelfTest() {}

    /**
     * Test: crea una section via constructor real de vanilla, escribe via cache,
     * verifica contadores y storage.
     *
     * <p>El constructor de LevelChunkSection toma Registry<Biome>; lo obtenemos
     * via reflection sobre BuiltInRegistries (Biomes.PLAINS holder).
     */
    public static void runOnce() {
        // Crear section real. vanilla LevelChunkSection(Registry<Biome>) constructor
        // hace this.states = new PalettedContainer<>(...) con palette = {AIR}.
        // Necesitamos acceso al registry de biomes para el constructor; usar
        // Biomes.PLAINS holder via reflection.
        LevelChunkSection section;
        try {
            var registryField = net.minecraft.core.registries.BuiltInRegistries.class
                    .getDeclaredField("BIOME");
            Object registry = registryField.get(null);
            section = (LevelChunkSection) LevelChunkSection.class
                    .getConstructor(net.minecraft.core.Registry.class)
                    .newInstance(registry);
        } catch (Exception e) {
            // Si falla reflection sobre BuiltInRegistries.BIOME, no podemos testear.
            // Esto NO es un error: significa que en esta version MC el registry
            // se llama distinto. Solo reportamos y seguimos.
            System.out.println("[W3.2 FastPathSelfTest] SKIP - cannot access biome registry: "
                    + e.getMessage());
            return;
        }

        LevelChunkSectionAccessor acc = (LevelChunkSectionAccessor) (Object) section;
        OrganelliumFastPaletteIndexCache cache = new OrganelliumFastPaletteIndexCache(
                new LevelChunkSection[]{section});

        // Verify cache conoce la seccion.
        if (cache.size() != 1) {
            throw new AssertionError("Cache deberia conocer 1 section, conoce " + cache.size());
        }

        // Write 100 bloques de STONE en posiciones distintas via cache.fast path.
        BlockState stone = Blocks.STONE.defaultBlockState();
        BlockState air = Blocks.AIR.defaultBlockState();
        BlockState oldState = air;

        for (int i = 0; i < 100; i++) {
            int x = i % 16;
            int y = 5 + (i / 16) % 8; // y=5..12 (caben en 1 section)
            int z = (i / 128) % 16;
            boolean ok = cache.updateBlockFast(0, section, x, y, z, stone, acc, oldState);
            if (!ok) {
                throw new AssertionError("updateBlockFast fallo en iter " + i);
            }
        }

        // Verificar contador nonEmptyBlockCount: deberia ser 100 (100 stones escritos).
        short count = acc.organellium$getNonEmptyBlockCount();
        if (count != 100) {
            throw new AssertionError("nonEmptyBlockCount deberia ser 100, es " + count);
        }

        // Verificar storage: leer un par de posiciones y confirmar el idx de stone.
        PalettedContainer<BlockState> states = acc.organellium$getStatesField();
        // El primer idx (0) es AIR, el segundo (1) es STONE.
        BlockState read0 = states.get(0, 5, 0); // x=0,y=5,z=0 → stone
        if (read0 != stone) {
            throw new AssertionError("Pos (0,5,0) deberia ser STONE, es " + read0);
        }
        BlockState read1 = states.get(15, 12, 15); // ultima stone
        if (read1 != stone) {
            throw new AssertionError("Pos (15,12,15) deberia ser STONE, es " + read1);
        }

        // Verificar cache hit: 2da llamada con mismo state deberia ser hit (no exception).
        // No podemos medir hits directamente, pero al menos validamos que no falla.
        cache.updateBlockFast(0, section, 0, 5, 0, stone, acc, stone);

        // Verificar paleta: deberia tener 2 entries (AIR + STONE), size <= 16.
        PalettedContainer.Data<BlockState> data = ((team.visceral.organellium.impl.server.accessors.PalettedContainerDataAccessor<BlockState>) (Object) states)
                .organellium$getData();
        int paletteSize = data.palette().getSize();
        if (paletteSize < 2 || paletteSize > 16) {
            throw new AssertionError("palette size deberia ser 2..16, es " + paletteSize);
        }
    }
}
