// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// HOISTING DEL `Mth.lerp3` EN EL INTERPOLADOR (gate `organellium.fill.lerp3hoist`, default FALSE).
//
// QUE SE MIDIO (F1b.13, contadores `vec`/`ic` de la telemetria W3.10):
//   vec = 776 por chunk (~768 celdas)  => `NoiseChunkVectorFillMixin` cancela `fillAllDirectly`
//                                         una vez por celda (el cache cuyo noiseFiller ES un
//                                         interpolador): ese camino YA esta vectorizado.
//   ic  = 98.304 por chunk (768 x 128) => HAY UN SEGUNDO `CacheAllInCell` por celda, cuyo
//                                         noiseFiller es el ARBOL COMPLETO (add(finalDensity,
//                                         Beardifier)). Ese NO lo cubre el vectorizado: corre
//                                         vanilla y por cada punto llama al interpolador =>
//                                         `Mth.lerp3` = 7 lerps + 3 divisiones POR BLOQUE.
//
// LA ESTRUCTURA (identica a la del vectorizado, y por eso es BIT-EXACTO):
//   Mth.lerp3(fx, fy, fz, n000, n100, n010, n110, n001, n101, n011, n111) = lerp(fz, A, B)
//   A = lerp(fy, lerp(fx, n000, n100), lerp(fx, n010, n110))
//   B = lerp(fy, lerp(fx, n001, n101), lerp(fx, n011, n111))
// **A y B dependen solo de fx y fy** => dentro del loop interno (z) son CONSTANTES. El loop del
// `fillAllDirectly` de ese cache varia z en la iteracion mas interna, asi que se recalcularian
// 128 veces por celda para nada. Se cachean por (fx, fy) y se deja `lerp(fz, a, b)`.
// MISMA expresion, MISMO orden de operaciones => bit-exacto.
//
// Los parametros del `lerp3` ya vienen como argumentos del `@Redirect` => NO hace falta ningun
// access transformer para las esquinas (o_O)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.util.Mth;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import team.visceral.organellium.worldgen.fastnoise.OrganelliumNoiseFillDispatcher;

@Mixin(targets = "net.minecraft.world.level.levelgen.NoiseChunk$NoiseInterpolator")
public abstract class NoiseInterpolatorLerp3HoistMixin {

    @Unique
    private static final boolean ORGANELLIUM$HOIST =
            Boolean.parseBoolean(System.getProperty("organellium.fill.lerp3hoist", "false"));

    /** NaN a proposito: NaN != NaN => la primera comparacion siempre falla y fuerza el recalculo. */
    @Unique
    private double organellium$lastFx = Double.NaN;
    @Unique
    private double organellium$lastFy = Double.NaN;
    @Unique
    private double organellium$a;
    @Unique
    private double organellium$b;

    @Redirect(
            method = "compute",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/util/Mth;lerp3(DDDDDDDDDDD)D")
    )
    private double organellium$hoistedLerp3(double fx, double fy, double fz,
                                            double n000, double n100, double n010, double n110,
                                            double n001, double n101, double n011, double n111) {
        if (!ORGANELLIUM$HOIST) {
            return Mth.lerp3(fx, fy, fz, n000, n100, n010, n110, n001, n101, n011, n111);
        }
        if (fx != this.organellium$lastFx || fy != this.organellium$lastFy) {
            this.organellium$lastFx = fx;
            this.organellium$lastFy = fy;
            this.organellium$a = Mth.lerp(fy, Mth.lerp(fx, n000, n100), Mth.lerp(fx, n010, n110));
            this.organellium$b = Mth.lerp(fy, Mth.lerp(fx, n001, n101), Mth.lerp(fx, n011, n111));
        }
        OrganelliumNoiseFillDispatcher.noteLerp3Hoist();
        return Mth.lerp(fz, this.organellium$a, this.organellium$b);
    }
}
