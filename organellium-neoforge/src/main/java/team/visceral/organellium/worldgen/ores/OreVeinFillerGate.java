// [DELTA] Organellium (2026-10-18) - Module: neoforge
package team.visceral.organellium.worldgen.ores;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;

/**
 * [DELTA] Envoltorio del filler de VETAS de ruido ({@code OreVeinifier}): <b>early-out
 * por rango Y</b> (+ sonda opcional).
 *
 * <p><b>El hallazgo</b> (verdad de codigo, {@code OreVeinifier.create}): el primer
 * {@code DensityFunction.compute()} corre <b>incondicionalmente, por bloque</b>, y el
 * chequeo de rango Y ({@code k >= 0 && j >= 0}) viene <b>DESPUES</b>. Los dos
 * {@code VeinType} de vanilla son:</p>
 *
 * <pre>
 *   COPPER  y in [0, 50]      IRON  y in [-60, -8]
 * </pre>
 *
 * <p>=> la UNION es {@code [-60, 50]}, y el mundo va de -64 a 320: <b>la mayor parte del
 * volumen no puede tener veta</b>, y hoy se paga el compute igual. Saltear antes del
 * compute es <b>BIT-EXACTO</b> por construccion:</p>
 * <ol>
 *   <li>antes del {@code compute} no se consumio <b>ningun RNG</b> => el orden de
 *       {@code nextFloat} no cambia;</li>
 *   <li>el {@code compute} de {@code vein_toggle} es <b>puro</b> => saltearlo no tiene
 *       efecto lateral;</li>
 *   <li>con {@code y} fuera de {@code [-60, 50]} vanilla devuelve {@code null}
 *       <b>siempre</b> (para AMBOS tipos la rama de rango es falsa) => mismo resultado.</li>
 * </ol>
 *
 * <p><b>Kill-switch</b>: {@code -Dorganellium.ores.veinYGate=false} vuelve al camino
 * vanilla exacto. <b>Sin entrada en {@code MixinPlugin.FLAG_GATED_MIXINS}</b> a proposito:
 * el mixin siempre aplica y el flag se lee ACA (patron documentado en {@code evaluateFlag};
 * si estuviera gateado por el plugin, el default del gate y el del codigo serian opuestos
 * = el bug sistemico de flags). Con los dos flags OFF, {@link #wrap} devuelve el filler
 * ORIGINAL: cero overhead, vanilla exacto. (^o_^o)</p>
 */
public final class OreVeinFillerGate implements NoiseChunk.BlockStateFiller {

    public static final String FLAG_Y_GATE = "organellium.ores.veinYGate";

    /** Union de los rangos de los dos {@code VeinType}: COPPER 0..50, IRON -60..-8. */
    public static final int Y_MAX = 50;
    public static final int Y_MIN = -60;

    private final NoiseChunk.BlockStateFiller delegate;
    private final boolean yGate;
    private final boolean probe;

    public OreVeinFillerGate(NoiseChunk.BlockStateFiller delegate, boolean yGate, boolean probe) {
        this.delegate = delegate;
        this.yGate = yGate;
        this.probe = probe;
    }

    /** Puro y testeable: fuera del rango Y la veta NO puede existir (argumento en la cabecera). */
    public static boolean skipY(int y) {
        return y > Y_MAX || y < Y_MIN;
    }

    @Override
    public BlockState calculate(DensityFunction.FunctionContext ctx) {
        int y = ctx.blockY();
        if (this.yGate && skipY(y)) {
            if (this.probe) {
                OreVeinProbe.recordOutOfY();
            }
            return null;
        }
        if (!this.probe) {
            return this.delegate.calculate(ctx);
        }
        long t0 = System.nanoTime();
        BlockState state = this.delegate.calculate(ctx);
        OreVeinProbe.record(System.nanoTime() - t0, state);
        return state;
    }

    /**
     * Punto de entrada del mixin. Con los dos flags OFF devuelve el filler ORIGINAL
     * (identidad: ni un envoltorio, ni un branch de mas por bloque).
     */
    public static NoiseChunk.BlockStateFiller wrap(NoiseChunk.BlockStateFiller raw) {
        boolean y = Boolean.parseBoolean(System.getProperty(FLAG_Y_GATE, "true"));
        boolean p = OreVeinProbe.on();
        if (!y && !p) {
            return raw;
        }
        if (p) {
            OreVeinProbe.onChunk();
        }
        return new OreVeinFillerGate(raw, y, p);
    }
}
