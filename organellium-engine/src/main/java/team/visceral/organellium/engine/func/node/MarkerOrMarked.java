package team.visceral.organellium.engine.func.node;

import team.visceral.organellium.engine.func.DensityFunction;

/**
 * Port of MC's {@code DensityFunctions.MarkerOrMarked} (1.21.1) — the common
 * interface of {@link Marker} and wrapped marked nodes (used by the codec).
 */
// [DELTA] — F8.1: MarkerOrMarked del AST de DFs.
public interface MarkerOrMarked extends DensityFunction {

    Marker.Type type();

    DensityFunction wrapped();

    @Override
    default DensityFunction mapAll(Visitor visitor) {
        return new Marker(type(), wrapped().mapAll(visitor));
    }
}
