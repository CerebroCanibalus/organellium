// [DELTA]
package team.visceral.organellium.render.lighting;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.support.TestBootstrap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] LUMINA (2026-10-21): EL CONTRATO DE LOS EMISORES DE LORE.
 *
 * <p><b>POR QUE ESTE TEST EXISTE</b>: el 2026-10-21 el General crasheó al encender el redstone.
 * La causa fue mia: {@code LevelChunkSection.getBlockState} pide las coordenadas <b>RELATIVAS</b> a
 * la seccion (0..15) y yo le pase las <b>ABSOLUTAS</b> (seccion*16 + x) =&gt; el indice del
 * paletado se salia de rango ({@code The value -233 is not in the specified inclusive range of 0 to
 * 4095}) y el juego reventaba.</p>
 *
 * <p>Este test fija el contrato: las RELATIVAS van a la seccion, las ABSOLUTAS al nivel.</p>
 */
class LoreEmittersTest {

    /**
     * [DELTA] (2026-11-14) EL ARRANQUE QUE FALTABA (y que envenenaba la suite ENTERA).
     *
     * <p>Sin `TestBootstrap.vanilla()` el `Blocks.<clinit>` revienta con el NPE de `FeatureFlags`
     * (ver la cabecera de `TestBootstrap`) y, como el fallo deja la clase `Blocks` en
     * `NoClassDefFoundError` PARA TODO EL JVM, los tests que corrian DESPUES en la misma suite
     * (`MallaAlmacenTest`, `MesherGreedyTest`, `PaletaLodTest`...) fallaban tambien, con un
     * sintoma (`SoundEvents`) que no tenia nada que ver. Medido el 2026-11-14: 5 fallos propios y
     * 48 de rebote. (x_x)</p>
     */
    @BeforeAll
    static void arrancarVanilla() {
        TestBootstrap.vanilla();
    }

    @Test
    void theRedstoneWireIsAnEmitterOnlyWhenItHasSignal() {
        // El polvo apagado (POWER = 0) NO ilumina; el encendido (POWER > 0) SI.
        BlockState off = Blocks.REDSTONE_WIRE.defaultBlockState();
        assertEquals(0, LoreEmitters.level(off, null, null), "el polvo sin senal no ilumina");

        BlockState on = Blocks.REDSTONE_WIRE
                .defaultBlockState()
                .setValue(net.minecraft.world.level.block.RedStoneWireBlock.POWER, 7);
        assertEquals(7, LoreEmitters.level(on, null, null), "el polvo con senal ilumina (nivel 7)");
    }

    @Test
    void theRedstoneBlockAlwaysEmitsALittle() {
        // El General: "el bloque de redstone que siempre debe emitir poquito".
        BlockState state = Blocks.REDSTONE_BLOCK.defaultBlockState();
        int level = LoreEmitters.level(state, null, null);
        assertTrue(level > 0 && level <= 4, "el bloque de redstone emite poquito (nivel 3), fue " + level);
        assertTrue(LoreEmitters.color(state) != null, "el bloque de redstone tiene color propio");
    }

    @Test
    void theMagmaOnlyEmitsWhenThereIsMagmaBelow() {
        BlockState magma = Blocks.MAGMA_BLOCK.defaultBlockState();
        assertEquals(0, LoreEmitters.level(magma, null, null), "el magma solo no ilumina");
        assertEquals(8, LoreEmitters.level(magma, null, magma), "el magma con magma debajo ilumina (nivel 8)");
    }

    @Test
    void theBelowOfRejectsTheAbsoluteCoordinates() {
        // El crash medido (2026-10-21): las ABSOLUTAS al `LevelChunkSection.getBlockState` reventan
        // el paletado ("The value -233 is not in the specified inclusive range of 0 to 4095").
        // Ahora la validacion lo corta ANTES, con un mensaje que se lee en un segundo.
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> LoreEmitters.belowOf(null, null, 100, 65, 200, 100, 65, 200));
        assertTrue(e.getMessage().contains("RELATIVAS"),
                "el error tiene que decir que las coordenadas son relativas: " + e.getMessage());
    }

    @Test
    void theBelowOfAcceptsTheRelativeCoordinates() {
        // Las relativas (0..15) pasan la validacion; sin seccion y sin nivel no hay bloque debajo,
        // pero NO hay crash (que era el bug).
        BlockState below = LoreEmitters.belowOf(null, null, 0, 1, 0, 100, 65, 200);
        assertTrue(below == null, "sin seccion ni nivel no hay bloque de abajo");
    }

    @Test
    void thePlainBlocksAreNotCandidates() {
        assertTrue(!LoreEmitters.isCandidate(Blocks.STONE.defaultBlockState()),
                "la piedra no es candidata (el caso comun: el early-out) ");
        assertTrue(LoreEmitters.isCandidate(Blocks.REDSTONE_WIRE.defaultBlockState()));
        assertTrue(LoreEmitters.isCandidate(Blocks.REDSTONE_BLOCK.defaultBlockState()));
        assertTrue(LoreEmitters.isCandidate(Blocks.MAGMA_BLOCK.defaultBlockState()));
        assertTrue(LoreEmitters.isCandidate(Blocks.TORCHFLOWER.defaultBlockState()));
    }

    @Test
    void theTorchflowerIsALoreEmitter() {
        BlockState state = Blocks.TORCHFLOWER.defaultBlockState();
        assertEquals(2, LoreEmitters.level(state, null, null), "el torchflower ilumina (nivel 2)");
        assertSame(Blocks.TORCHFLOWER.defaultBlockState().getBlock(), state.getBlock());
    }
}
