// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// BEARDIFIER POR ARRAYS. ORIGEN: C2ME (ishland) `opts-worldgen-vanilla/.../structure_weight_sampler`,
// MIT. Adaptado a 1.21.1 -- la version de C2ME es de 1.20.1 y NO compila aca (ver abajo).
//
// POR QUE EXISTE: `Beardifier` se suma a `finalDensity` (`DensityFunctions.add(finalDensity,
// BeardifierMarker)`), asi que `compute` corre UNA VEZ POR BLOQUE (~98k por chunk, la misma
// poblacion que el fill). Vanilla, en cada llamada:
//   - recorre `pieceIterator` y `junctionIterator` (dos `ObjectListIterator` de fastutil),
//   - y termina con `back(Integer.MAX_VALUE)` en cada uno.
// Con listas VACIAS -- el caso comun, cuando no hay estructura cerca -- igual se pagan dos
// `hasNext()` y dos `back()`. Con listas llenas se paga ademas el `next()` virtual por elemento.
//
// QUE HACE: convierte los iteradores a ARRAYS una vez y recorre con for-each sobre array (sin
// dispatch virtual, sin `back()`). Ademas inlinea `getBuryContribution`.
//
// BIT-EXACTITUD (la parte que hay que probar, no afirmar):
//   - `getBuryContribution` vanilla (1.21.1): `Mth.length(a,b,c)` + `Mth.clampedMap(d0,0,6,1,0)`.
//     `clampedMap = clampedLerp(1,0, inverseLerp(d0,0,6))` y `inverseLerp(d0,0,6) = d0/6`.
//     `clampedLerp(1,0,t)` con `t=d0/6`: `t>1 -> 0.0`, si no `lerp(t,1,0) = 1.0 + t*(0.0-1.0)`.
//     `t*(0.0-1.0)` es EXACTAMENTE `-t` (la negacion en IEEE754 es exacta) y `1.0 + (-t)` es
//     exactamente `1.0 - t`. Y `d0` es un `sqrt`, siempre >= 0 => la rama `t<0` es inalcanzable.
//     => `if (d0 > 6.0) 0.0 else 1.0 - d0/6.0` es IDENTICO BIT A BIT. Se conserva `Mth.length`
//     (que en 1.21.1 ya es `Math.sqrt(lengthSquared)`) para no cambiar la fuente del valor.
//   - El resto del cuerpo es vanilla VERBATIM, solo cambia de donde sale la lista.
//
// COMPATIBILIDAD CON `BeardifierBoundsMixin` (el acotado de CellBounds): los dos inyectan en
// `compute` HEAD. Mixin emite el chequeo de cancelacion ENTRE handlers, asi que si el acotado
// resuelve "fuera de cotas => 0.0" este handler no corre; y si corre, calcula el valor completo.
// LAS DOS RESPUESTAS SON CORRECTAS, en cualquier orden. Los arrays se arman PEREZOSAMENTE en el
// primer `compute` (no en `<init>`) justamente para no depender del orden de los `<init>`.
//
// LANDMINE 1.20.1 -> 1.21.1 (por eso NO se copia su cuerpo): en 1.20.1 `getBuryContribution` toma
// INTS y parte el argumento del medio por 2 adentro; en 1.21.1 toma DOUBLES y el que divide es el
// LLAMADOR (`(double)i2 / 2.0`). Escribirlo "como C2ME" dividiria DOS VECES y aplanaria toda
// estructura enterrada. Y `TerrainAdjustment.ENCAPSULATE` no existe antes de 1.20.2: su switch
// tiene 4 casos, el nuestro necesita 5.
//
// Flag: `organellium.beardifier.fast` (default FALSE hasta medir).
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import com.google.common.collect.Iterators;
import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Beardifier.class)
public abstract class BeardifierFastComputeMixin {

    @Shadow @Final protected ObjectListIterator<Beardifier.Rigid> pieceIterator;
    @Shadow @Final protected ObjectListIterator<JigsawJunction> junctionIterator;

    /** `protected static` en 1.21.1: se sombrea para poder llamarlo desde otro paquete. */
    @Shadow
    protected static double getBeardContribution(int x, int y, int z, int yy) {
        throw new AssertionError();
    }

    @Unique private Beardifier.Rigid[] organellium$pieces;
    @Unique private JigsawJunction[] organellium$junctions;

    @Inject(method = "compute", at = @At("HEAD"), cancellable = true)
    private void organellium$fastCompute(DensityFunction.FunctionContext pos,
                                         CallbackInfoReturnable<Double> cir) {
        if (this.organellium$pieces == null) {
            // `Iterators.toArray` NO consume de forma destructiva: deja el iterador al final, y el
            // `back` lo devuelve al principio. Hay que hacerlo SIEMPRE: el `compute` de vanilla
            // (si este mixin estuviera apagado para una instancia) recorre desde la posicion actual.
            this.organellium$pieces = Iterators.toArray(this.pieceIterator, Beardifier.Rigid.class);
            this.pieceIterator.back(Integer.MAX_VALUE);
            this.organellium$junctions = Iterators.toArray(this.junctionIterator, JigsawJunction.class);
            this.junctionIterator.back(Integer.MAX_VALUE);
        }

        final int x = pos.blockX();
        final int y = pos.blockY();
        final int z = pos.blockZ();
        double d = 0.0;

        for (Beardifier.Rigid rigid : this.organellium$pieces) {
            final BoundingBox box = rigid.box();
            final int delta = rigid.groundLevelDelta();
            final int dx = Math.max(0, Math.max(box.minX() - x, x - box.maxX()));
            final int dz = Math.max(0, Math.max(box.minZ() - z, z - box.maxZ()));
            final int groundY = box.minY() + delta;
            final int dy = y - groundY;

            final int mid = switch (rigid.terrainAdjustment()) {
                case NONE -> 0;
                case BURY, BEARD_THIN -> dy;
                case BEARD_BOX -> Math.max(0, Math.max(groundY - y, y - box.maxY()));
                case ENCAPSULATE -> Math.max(0, Math.max(box.minY() - y, y - box.maxY()));
            };

            d += switch (rigid.terrainAdjustment()) {
                case NONE -> 0.0;
                // Inlineado (ver bit-exactitud en la cabecera). Solo se llama desde aca.
                case BURY -> organellium$bury((double) dx, (double) mid / 2.0, (double) dz);
                case BEARD_THIN, BEARD_BOX -> getBeardContribution(dx, mid, dz, dy) * 0.8;
                case ENCAPSULATE -> organellium$bury((double) dx / 2.0, (double) mid / 2.0, (double) dz / 2.0) * 0.8;
            };
        }

        for (JigsawJunction junction : this.organellium$junctions) {
            final int rx = x - junction.getSourceX();
            final int ry = y - junction.getSourceGroundY();
            final int rz = z - junction.getSourceZ();
            d += getBeardContribution(rx, ry, rz, ry) * 0.4;
        }

        cir.setReturnValue(d);
    }

    /**
     * Copia de `Beardifier.getBuryContribution` con `Mth.clampedMap` resuelto. Ver la cabecera: es
     * bit-exacto porque `lerp(t, 1.0, 0.0)` es `1.0 + t*(-1.0)` == `1.0 - t` y `d0 >= 0` siempre.
     */
    @Unique
    private static double organellium$bury(double a, double b, double c) {
        final double d0 = Mth.length(a, b, c);
        if (d0 > 6.0) {
            return 0.0;
        }
        return 1.0 - d0 / 6.0;
    }
}
