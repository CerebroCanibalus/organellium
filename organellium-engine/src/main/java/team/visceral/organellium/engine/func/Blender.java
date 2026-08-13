package team.visceral.organellium.engine.func;

/**
 * Minimal {@code Blender} — in the functional engine (new worlds, blend=0)
 * blending is the identity: {@code blendDensity} returns the input unchanged.
 * The NeoForge bridge can substitute a real blender for old chunks (8.3).
 */
// [DELTA] — F8.1: Blender mínimo (mundos nuevos = identidad).
public interface Blender {

    Blender EMPTY = (context, density) -> density;

    static Blender empty() {
        return EMPTY;
    }

    /** MC {@code Blender.blendDensity(FunctionContext, double)}. */
    double blendDensity(DensityFunction.FunctionContext context, double density);
}