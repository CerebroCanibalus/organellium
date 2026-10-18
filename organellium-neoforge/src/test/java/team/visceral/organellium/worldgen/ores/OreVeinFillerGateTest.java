// [DELTA] Organellium (2026-10-18) - Module: neoforge
package team.visceral.organellium.worldgen.ores;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] D2: contrato del early-out por rango Y del filler de vetas.
 *
 * <p>Lo que se prueba NO es la matematica del ruido (esa es vanilla y queda intacta): es
 * que el envoltorio <b>no llame al filler original</b> cuando el bloque no puede tener
 * veta, y que <b>si lo llame</b> en el borde exacto del rango. Ese es todo el contrato que
 * la bit-exactitud necesita. (^o_^o)</p>
 */
class OreVeinFillerGateTest {

    private static DensityFunction.FunctionContext ctx(int y) {
        return new DensityFunction.FunctionContext() {
            @Override
            public int blockX() {
                return 0;
            }

            @Override
            public int blockY() {
                return y;
            }

            @Override
            public int blockZ() {
                return 0;
            }
        };
    }

    /** Filler que solo cuenta: devuelve null para que el test no dependa del registro de bloques. */
    private static NoiseChunk.BlockStateFiller counting(AtomicInteger counter) {
        return c -> {
            counter.incrementAndGet();
            return null;
        };
    }

    @Test
    void fueraDeRango_noLlamaAlDelegate_yDevuelveNull() {
        AtomicInteger calls = new AtomicInteger();
        OreVeinFillerGate gate = new OreVeinFillerGate(counting(calls), true, false);

        assertNull(gate.calculate(ctx(51)), "y=51 esta sobre COPPER(0..50)");
        assertNull(gate.calculate(ctx(320)), "techo del mundo");
        assertNull(gate.calculate(ctx(-61)), "y=-61 esta bajo IRON(-60..-8)");
        assertNull(gate.calculate(ctx(-64)), "piso del mundo");
        assertEquals(0, calls.get(), "fuera de rango el delegate NO debe llamarse");
    }

    @Test
    void bordeExacto_delRango_delega() {
        AtomicInteger calls = new AtomicInteger();
        OreVeinFillerGate gate = new OreVeinFillerGate(counting(calls), true, false);

        gate.calculate(ctx(OreVeinFillerGate.Y_MAX));
        gate.calculate(ctx(OreVeinFillerGate.Y_MIN));
        gate.calculate(ctx(0));
        assertEquals(3, calls.get(), "los bordes inclusivos y el centro SI se delegan");
    }

    @Test
    void gateApagado_delegaSiempre() {
        AtomicInteger calls = new AtomicInteger();
        OreVeinFillerGate gate = new OreVeinFillerGate(counting(calls), false, false);

        gate.calculate(ctx(320));
        gate.calculate(ctx(-64));
        assertEquals(2, calls.get(), "con el gate apagado el camino es vanilla exacto");
    }

    @Test
    void skipY_esLaUnionDeLosDosRangos() {
        assertFalse(OreVeinFillerGate.skipY(50), "COPPER max");
        assertFalse(OreVeinFillerGate.skipY(0), "COPPER min");
        assertFalse(OreVeinFillerGate.skipY(-8), "IRON max");
        assertFalse(OreVeinFillerGate.skipY(-60), "IRON min");
        assertTrue(OreVeinFillerGate.skipY(51));
        assertTrue(OreVeinFillerGate.skipY(-61));
    }

    @Test
    void elEnvoltorioSiempreDevuelveLoDelDelegate() {
        BlockState sentinel = null;
        AtomicInteger calls = new AtomicInteger();
        OreVeinFillerGate gate = new OreVeinFillerGate(c -> {
            calls.incrementAndGet();
            return sentinel;
        }, true, false);

        assertEquals(sentinel, gate.calculate(ctx(0)));
        assertEquals(1, calls.get());
    }
}
