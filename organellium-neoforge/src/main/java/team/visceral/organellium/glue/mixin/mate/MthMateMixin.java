// [DELTA] MATE (2026-12-19) - Module: neoforge
//
// LAS INTERPOLACIONES Y EL CLAMP DE `Mth`: una sola redondeada con FMA (`Math.fma`) y dos ramas
// en `clamp`. No se toca `sin`/`cos` (vanilla ya usa su tabla) ni `BlockPos` (vanilla ya empaqueta
// en bits). Con `organellium.mate=false` los mixins ni se aplican (vanilla exacto). (o_-)
package team.visceral.organellium.glue.mixin.mate;

import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import team.visceral.organellium.glue.mate.Matematicas;

@Mixin(Mth.class)
public abstract class MthMateMixin {

    @Overwrite
    public static float lerp(float delta, float start, float end) {
        return Matematicas.lerp(delta, start, end);
    }

    @Overwrite
    public static double lerp(double delta, double start, double end) {
        return Matematicas.lerp(delta, start, end);
    }

    @Overwrite
    public static float clampedLerp(float start, float end, float delta) {
        return Matematicas.clampedLerp(start, end, delta);
    }

    @Overwrite
    public static double clampedLerp(double start, double end, double delta) {
        return Matematicas.clampedLerp(start, end, delta);
    }

    @Overwrite
    public static int clamp(int value, int min, int max) {
        return Matematicas.clamp(value, min, max);
    }

    @Overwrite
    public static long clamp(long value, long min, long max) {
        return Matematicas.clamp(value, min, max);
    }

    @Overwrite
    public static float clamp(float value, float min, float max) {
        return Matematicas.clamp(value, min, max);
    }

    @Overwrite
    public static double clamp(double value, double min, double max) {
        return Matematicas.clamp(value, min, max);
    }
}
