// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// PRESERVACION DE IDENTIDAD EN EL ARBOL DE DENSIDAD (mapAll).
// ORIGEN: FastChunkGen (Misanthropy) `opts/worldgen/vanilla/mixin/density_function_identity`, MIT.
//
// POR QUE EXISTE: cada `mapAll` de vanilla termina en `visitor.apply(new X(hijos.mapAll(v), ...))`.
// Si el visitor NO cambio nada, el nodo nuevo es ESTRUCTURALMENTE igual al viejo pero es OTRA
// instancia. Vanilla SIEMPRE aloca uno nuevo. Este archivo devuelve `this` cuando los hijos
// mapeados son identicos a los originales.
//
// QUE SE GANA, Y QUE NO (importante, para no vender de mas):
//   - SI: no se aloca un record por nodo por recorrido. El arbol se recorre VARIAS veces por chunk
//     (el `NoiseRouter.mapAll` del constructor de `NoiseChunk` es uno de esos puntos: lo confirma
//     nuestro propio `NoiseChunkSharedNoiseMixin`, que engancha justo ahi). Son cientos de
//     alocaciones diminutas por chunk.
//   - NO: el `Map<DensityFunction, DensityFunction> wrapped` de `NoiseChunk`/`RandomState` YA
//     acierta sin esto, porque `equals` de un record es ESTRUCTURAL. La identidad no "arregla" el
//     mapa; solo evita la basura. Efecto esperado: PEQUENO. Por eso va gateado y hay que medirlo
//     antes de encenderlo (regla 14: sin metrica no se declara nada). (o^_^o)
//
// LANDMINE MEDIDO (costo: un A/B entero, 3 corridas de B crasheadas en el bootstrap):
//   **`@WrapOperation` de MixinExtras exige que el handler devuelva el tipo EXACTO de la operacion.**
//   Un supertipo NO sirve -- NI EN EL RETORNO NI EN LOS PARAMETROS. Los dos errores textuales son:
//       "Found unexpected return type X, expected Y"
//       "Found unexpected argument type java.lang.Object at index 0, expected Z"
//   (`@Coerce` es la valvula de escape cuando el tipo real NO es nombrable desde nuestro paquete;
//   si es publico, va tal cual: p.ej. `ToFloatFunction`, no `Object`.)
//   Los handlers de `NEW` tienen que devolver el tipo del CONSTRUCTOR (p.ej. `DensityFunctions$Clamp`),
//   no `DensityFunction`. Y los de `create(...)` devuelven lo que devuelve `create`. Escribirlos con
//   el supertipo COMPILA perfecto: el fallo solo aparece cuando el flag se enciende y Mixin aplica.
//   Leccion de metodo: un mixin gateado NUNCA se valida hasta que se enciende; el primer encendido
//   ES el test. (mu_μ)
//
// LANDMINE 2 (medido en el MISMO encendido): un `create(...)` SIN CALIFICAR dentro de un record
// anidado resuelve al estatico DE ESE RECORD, no al de la interfaz que lo contiene. En
// `CubicSpline$Multipoint.mapAll` el `create(...)` es `CubicSpline$Multipoint.create`, NO
// `CubicSpline.create`. El sintoma es `Scanned 0 target(s)` (no matchea nada) y con
// `defaultRequire: 1` eso es un crash al arrancar. El target tiene que nombrar la clase DONDE ESTA
// DECLARADO el metodo. (0_0)
//
// POR QUE LOS 6 ULTIMOS SI SE PUEDEN (antes estaban descartados): sus tipos de retorno son
// package-private en vanilla, pero el AT YA los expone (`DensityFunctions$Ap2`, `$Mapped`,
// `$TwoArgumentSimpleFunction`, `$MulOrAdd`, `$HolderHolder` y sus constructores). El bloqueo era
// mio por no mirar el accesstransformer.
//
// Flag: `organellium.df.identity` (default FALSE hasta medir).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.Holder;
import net.minecraft.util.CubicSpline;
import net.minecraft.util.ToFloatFunction;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;

import java.util.List;

/** `Clamp(input, min, max)` -> `(LDensityFunction;DD)V`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Clamp")
abstract class DensityFunctionIdentityMixin_Clamp {

    @Shadow @Final private DensityFunction input;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction;DD)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Clamp;"))
    private DensityFunctions.Clamp organellium$keepIfUnchanged(DensityFunction mapped, double min, double max,
                                                               Operation<DensityFunctions.Clamp> original) {
        return mapped == this.input ? (DensityFunctions.Clamp) (Object) this : original.call(mapped, min, max);
    }
}

/** `BlendDensity(input)` -> `(LDensityFunction;)V`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$BlendDensity")
abstract class DensityFunctionIdentityMixin_BlendDensity {

    @Shadow @Final private DensityFunction input;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$BlendDensity;"))
    private DensityFunctions.BlendDensity organellium$keepIfUnchanged(DensityFunction mapped,
                                                                     Operation<DensityFunctions.BlendDensity> original) {
        return mapped == this.input ? (DensityFunctions.BlendDensity) (Object) this : original.call(mapped);
    }
}

/** `Noise(noise, xzScale, yScale)` -> `(LNoiseHolder;DD)V`. El visitor pasa por `visitNoise`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Noise")
abstract class DensityFunctionIdentityMixin_Noise {

    @Shadow @Final private DensityFunction.NoiseHolder noise;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction$NoiseHolder;DD)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Noise;"))
    private DensityFunctions.Noise organellium$keepIfUnchanged(DensityFunction.NoiseHolder mappedNoise,
                                                              double xz, double y,
                                                              Operation<DensityFunctions.Noise> original) {
        return mappedNoise == this.noise ? (DensityFunctions.Noise) (Object) this : original.call(mappedNoise, xz, y);
    }
}

/** `Shift(offsetNoise)` -> `(LNoiseHolder;)V`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Shift")
abstract class DensityFunctionIdentityMixin_Shift {

    @Shadow @Final private DensityFunction.NoiseHolder offsetNoise;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction$NoiseHolder;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Shift;"))
    private DensityFunctions.Shift organellium$keepIfUnchanged(DensityFunction.NoiseHolder mapped,
                                                              Operation<DensityFunctions.Shift> original) {
        return mapped == this.offsetNoise ? (DensityFunctions.Shift) (Object) this : original.call(mapped);
    }
}

/** `ShiftA(offsetNoise)` -> `(LNoiseHolder;)V`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$ShiftA")
abstract class DensityFunctionIdentityMixin_ShiftA {

    @Shadow @Final private DensityFunction.NoiseHolder offsetNoise;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction$NoiseHolder;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$ShiftA;"))
    private DensityFunctions.ShiftA organellium$keepIfUnchanged(DensityFunction.NoiseHolder mapped,
                                                               Operation<DensityFunctions.ShiftA> original) {
        return mapped == this.offsetNoise ? (DensityFunctions.ShiftA) (Object) this : original.call(mapped);
    }
}

/** `ShiftB(offsetNoise)` -> `(LNoiseHolder;)V`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$ShiftB")
abstract class DensityFunctionIdentityMixin_ShiftB {

    @Shadow @Final private DensityFunction.NoiseHolder offsetNoise;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction$NoiseHolder;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$ShiftB;"))
    private DensityFunctions.ShiftB organellium$keepIfUnchanged(DensityFunction.NoiseHolder mapped,
                                                               Operation<DensityFunctions.ShiftB> original) {
        return mapped == this.offsetNoise ? (DensityFunctions.ShiftB) (Object) this : original.call(mapped);
    }
}

/** `ShiftedNoise(shiftX, shiftY, shiftZ, xzScale, yScale, noise)`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$ShiftedNoise")
abstract class DensityFunctionIdentityMixin_ShiftedNoise {

    @Shadow @Final private DensityFunction shiftX;
    @Shadow @Final private DensityFunction shiftY;
    @Shadow @Final private DensityFunction shiftZ;
    @Shadow @Final private DensityFunction.NoiseHolder noise;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;DD"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction$NoiseHolder;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$ShiftedNoise;"))
    private DensityFunctions.ShiftedNoise organellium$keepIfUnchanged(
            DensityFunction mx, DensityFunction my, DensityFunction mz,
            double xz, double y, DensityFunction.NoiseHolder mappedNoise,
            Operation<DensityFunctions.ShiftedNoise> original) {
        if (mx == this.shiftX && my == this.shiftY && mz == this.shiftZ && mappedNoise == this.noise) {
            return (DensityFunctions.ShiftedNoise) (Object) this;
        }
        return original.call(mx, my, mz, xz, y, mappedNoise);
    }
}

/** `RangeChoice(input, min, max, whenInRange, whenOutOfRange)`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$RangeChoice")
abstract class DensityFunctionIdentityMixin_RangeChoice {

    @Shadow @Final private DensityFunction input;
    @Shadow @Final private DensityFunction whenInRange;
    @Shadow @Final private DensityFunction whenOutOfRange;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction;DD"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$RangeChoice;"))
    private DensityFunctions.RangeChoice organellium$keepIfUnchanged(
            DensityFunction mappedInput, double min, double max,
            DensityFunction mappedIn, DensityFunction mappedOut,
            Operation<DensityFunctions.RangeChoice> original) {
        if (mappedInput == this.input && mappedIn == this.whenInRange && mappedOut == this.whenOutOfRange) {
            return (DensityFunctions.RangeChoice) (Object) this;
        }
        return original.call(mappedInput, min, max, mappedIn, mappedOut);
    }
}

/** `Spline(spline)` -> `(Lnet/minecraft/util/CubicSpline;)V`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Spline")
abstract class DensityFunctionIdentityMixin_Spline {

    @Shadow @Final private CubicSpline<?, ?> spline;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/util/CubicSpline;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Spline;"))
    private DensityFunctions.Spline organellium$keepIfUnchanged(CubicSpline<?, ?> mappedSpline,
                                                                Operation<DensityFunctions.Spline> original) {
        return mappedSpline == this.spline ? (DensityFunctions.Spline) (Object) this : original.call(mappedSpline);
    }
}

/**
 * `WeirdScaledSampler(input, noise, rarityValueMapper)`.
 *
 * <p>El tercer parametro es un enum anidado que no se puede nombrar desde nuestro paquete => `@Coerce`.
 * El visitor NO lo transforma (no hay `visitRarity`), asi que se pasa tal cual al constructor original.
 */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$WeirdScaledSampler")
abstract class DensityFunctionIdentityMixin_WeirdScaledSampler {

    @Shadow @Final private DensityFunction input;
    @Shadow @Final private DensityFunction.NoiseHolder noise;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunction;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction$NoiseHolder;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$WeirdScaledSampler$RarityValueMapper;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$WeirdScaledSampler;"))
    private DensityFunctions.WeirdScaledSampler organellium$keepIfUnchanged(
            DensityFunction mappedInput, DensityFunction.NoiseHolder mappedNoise, @Coerce Object rarityMapper,
            Operation<DensityFunctions.WeirdScaledSampler> original) {
        if (mappedInput == this.input && mappedNoise == this.noise) {
            return (DensityFunctions.WeirdScaledSampler) (Object) this;
        }
        return original.call(mappedInput, mappedNoise, rarityMapper);
    }
}

/** `Mapped(type, input)` via `Mapped.create`. Su `mapAll` devuelve `Mapped`, no `DensityFunction`. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Mapped")
abstract class DensityFunctionIdentityMixin_Mapped {

    @Shadow @Final private DensityFunction input;

    @WrapOperation(method = "mapAll", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/DensityFunctions$Mapped;create("
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Mapped$Type;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Mapped;"))
    private DensityFunctions.Mapped organellium$keepIfUnchanged(DensityFunctions.Mapped.Type type,
                                                                DensityFunction mapped,
                                                                Operation<DensityFunctions.Mapped> original) {
        return mapped == this.input ? (DensityFunctions.Mapped) (Object) this : original.call(type, mapped);
    }
}

/** `Ap2` via `TwoArgumentSimpleFunction.create` (el tipo lo expone el AT). */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Ap2")
abstract class DensityFunctionIdentityMixin_Ap2 {

    @Shadow @Final private DensityFunction argument1;
    @Shadow @Final private DensityFunction argument2;

    @WrapOperation(method = "mapAll", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/levelgen/DensityFunctions$TwoArgumentSimpleFunction;create("
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$TwoArgumentSimpleFunction$Type;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$TwoArgumentSimpleFunction;"))
    private DensityFunctions.TwoArgumentSimpleFunction organellium$keepIfUnchanged(
            DensityFunctions.TwoArgumentSimpleFunction.Type type,
            DensityFunction mapped1, DensityFunction mapped2,
            Operation<DensityFunctions.TwoArgumentSimpleFunction> original) {
        if (mapped1 == this.argument1 && mapped2 == this.argument2) {
            return (DensityFunctions.TwoArgumentSimpleFunction) (Object) this;
        }
        return original.call(type, mapped1, mapped2);
    }
}

/** `MulOrAdd`: el recalculo de min/max con el MISMO input da los mismos valores. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$MulOrAdd")
abstract class DensityFunctionIdentityMixin_MulOrAdd {

    @Shadow @Final private DensityFunction input;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/world/level/levelgen/DensityFunctions$MulOrAdd$Type;"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunction;DDD)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$MulOrAdd;"))
    private DensityFunctions.MulOrAdd organellium$keepIfUnchanged(
            DensityFunctions.MulOrAdd.Type type, DensityFunction mappedInput,
            double min, double max, double argument,
            Operation<DensityFunctions.MulOrAdd> original) {
        return mappedInput == this.input
                ? (DensityFunctions.MulOrAdd) (Object) this
                : original.call(type, mappedInput, min, max, argument);
    }
}

/** `HolderHolder`: el hijo va dentro de un `Holder.Direct` nuevo => se compara el VALOR. */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$HolderHolder")
abstract class DensityFunctionIdentityMixin_HolderHolder {

    @Shadow @Final private Holder<DensityFunction> function;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/core/Holder;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$HolderHolder;"))
    private DensityFunctions.HolderHolder organellium$keepIfUnchanged(
            Holder<DensityFunction> mappedHolder,
            Operation<DensityFunctions.HolderHolder> original) {
        return mappedHolder.value() == this.function.value()
                ? (DensityFunctions.HolderHolder) (Object) this
                : original.call(mappedHolder);
    }
}

/** `Spline$Coordinate`: mismo caso que `HolderHolder` (holder nuevo, valor comparado). */
@Mixin(targets = "net.minecraft.world.level.levelgen.DensityFunctions$Spline$Coordinate")
abstract class DensityFunctionIdentityMixin_SplineCoordinate {

    @Shadow @Final private Holder<DensityFunction> function;

    @WrapOperation(method = "mapAll", at = @At(value = "NEW",
            target = "(Lnet/minecraft/core/Holder;)"
                    + "Lnet/minecraft/world/level/levelgen/DensityFunctions$Spline$Coordinate;"))
    private DensityFunctions.Spline.Coordinate organellium$keepIfUnchanged(
            Holder<DensityFunction> mappedHolder,
            Operation<DensityFunctions.Spline.Coordinate> original) {
        return mappedHolder.value() == this.function.value()
                ? (DensityFunctions.Spline.Coordinate) (Object) this
                : original.call(mappedHolder);
    }
}

/**
 * `CubicSpline$Multipoint`: otra firma (`CoordinateVisitor`), mismo mecanismo. La lista mapeada es
 * NUEVA aunque sus elementos no cambien, asi que se compara elemento por elemento por IDENTIDAD.
 */
@Mixin(targets = "net.minecraft.util.CubicSpline$Multipoint")
abstract class DensityFunctionIdentityMixin_CubicSplineMultipoint {

    @Shadow @Final private ToFloatFunction coordinate;
    @Shadow @Final private List<?> values;

    @WrapOperation(method = "mapAll", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/CubicSpline$Multipoint;create("
                    + "Lnet/minecraft/util/ToFloatFunction;[FLjava/util/List;[F)"
                    + "Lnet/minecraft/util/CubicSpline$Multipoint;"))
    private CubicSpline.Multipoint organellium$keepIfUnchanged(ToFloatFunction<?> mappedCoordinate, float[] locations,
                                                               List<?> mappedValues, float[] derivatives,
                                                               Operation<CubicSpline.Multipoint> original) {
        if (mappedCoordinate == this.coordinate && organellium$sameValues(mappedValues, this.values)) {
            return (CubicSpline.Multipoint) (Object) this;
        }
        return original.call(mappedCoordinate, locations, mappedValues, derivatives);
    }

    @Unique
    private static boolean organellium$sameValues(List<?> a, List<?> b) {
        final int n = a.size();
        if (n != b.size()) {
            return false;
        }
        for (int i = 0; i < n; i++) {
            if (a.get(i) != b.get(i)) {
                return false;
            }
        }
        return true;
    }
}
