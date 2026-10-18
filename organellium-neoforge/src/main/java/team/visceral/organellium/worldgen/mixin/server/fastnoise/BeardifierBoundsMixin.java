// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// BEARDIFIER ACOTADO: calcula un AABB con todo lo que el beardifier puede influir y responde
// "vale 0 exacto en esta caja?". ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland), MIT.
//
// POR QUE ES CRITICO (medido, no supuesto): con el Beardifier como desconocido, la sonda de CellBounds
// dio **99,4% de celdas sin veredicto y 0,5% salteable**, y el histograma mostro `Beardifier` como el
// UNICO nodo desconocido (612 de 612 chunks). El infinito del desconocido se SUMA hacia arriba y
// contamina el arbol entero. Acotarlo es lo que hace existir al mecanismo.
//
// QUE HACE:
//   - En `<init>` RETURN: recorre las piezas (`Rigid`) y los `JigsawJunction` y arma un AABB con
//     TODOS sus halos de +-12 (`Beardifier.BEARD_KERNEL_RADIUS`, el mismo culling que usa vanilla en
//     `forChunk`). Los iteradores se REBOBINAN: vanilla los vuelve a recorrer en `compute`.
//   - `organellium$zeroIn(caja)`: true si la caja cae FUERA del AABB => ninguna pieza la toca =>
//     aporta 0 EXACTO (no una cota: cero).
//   - BONUS: `compute` HEAD cancelable => si el punto esta fuera del AABB, devuelve 0.0 sin recorrer
//     nada. Es el mismo hecho aplicado al runtime del beardifier.
//
// SEGURIDAD (importa mas que la ganancia): si otro mod mete mixins en los terminos del beardifier, el
// AABB deja de describir la funcion. `onlyVanillaBeardTerms()` lo detecta con `@MixinMerged` y, ante
// la duda, el AABB pasa a ser el MUNDO ENTERO: `zeroIn` devuelve false siempre y el atajo de `compute`
// no se aplica. Conservador, nunca incorrecto (o_O)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import it.unimi.dsi.fastutil.objects.ObjectListIterator;
import net.minecraft.world.level.levelgen.Beardifier;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.TerrainAdjustment;
import net.minecraft.world.level.levelgen.structure.pools.JigsawJunction;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.spongepowered.asm.mixin.transformer.meta.MixinMerged;
import team.visceral.organellium.worldgen.cellbounds.IBeardBounds;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

@Mixin(Beardifier.class)
public abstract class BeardifierBoundsMixin implements IBeardBounds {

    @Shadow @Final protected ObjectListIterator<Beardifier.Rigid> pieceIterator;
    @Shadow @Final protected ObjectListIterator<JigsawJunction> junctionIterator;

    @Unique private int organellium$minX = Integer.MAX_VALUE;
    @Unique private int organellium$minY = Integer.MAX_VALUE;
    @Unique private int organellium$minZ = Integer.MAX_VALUE;
    @Unique private int organellium$maxX = Integer.MIN_VALUE;
    @Unique private int organellium$maxY = Integer.MIN_VALUE;
    @Unique private int organellium$maxZ = Integer.MIN_VALUE;
    @Unique private boolean organellium$bounded;

    /**
     * Cache: los terminos del beardifier son todos vanilla + nuestros? Se evalua UNA vez por JVM.
     * Si algo falla => false (y false significa "no acotar": el lado seguro).
     */
    @Unique
    private static volatile Boolean organellium$onlyVanilla;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$computeBounds(CallbackInfo ci) {
        if (!organellium$onlyVanillaTerms()) {
            // Alguien toco el beardifier: su AABB ya no describe la funcion => mundo entero.
            this.organellium$include(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                    Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
            this.organellium$bounded = true;
            return;
        }
        while (this.pieceIterator.hasNext()) {
            final Beardifier.Rigid rigid = this.pieceIterator.next();
            final TerrainAdjustment adjustment = rigid.terrainAdjustment();
            if (adjustment == TerrainAdjustment.NONE) {
                continue;
            }
            final BoundingBox box = rigid.box();
            // Defensa: un mod podria SUBTIPEAR el box o cambiar el tipo de ajuste. Si el termino no es
            // exactamente el que sabemos leer, no se acota nada.
            if (box.getClass() != BoundingBox.class
                    || (adjustment != TerrainAdjustment.BURY
                    && adjustment != TerrainAdjustment.BEARD_THIN
                    && adjustment != TerrainAdjustment.BEARD_BOX)) {
                this.organellium$include(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE,
                        Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE);
                continue;
            }
            // El ajuste depende del nivel de suelo de la pieza, no solo de su caja.
            final long groundY = (long) box.minY() + rigid.groundLevelDelta();
            this.organellium$include(box.minX() - 12L, Math.min(groundY, box.minY()) - 12L, box.minZ() - 12L,
                    box.maxX() + 12L, Math.max(groundY, box.maxY()) + 12L, box.maxZ() + 12L);
        }
        // REBOBINAR: vanilla recorre estos mismos iteradores en `compute`.
        this.pieceIterator.back(Integer.MAX_VALUE);

        while (this.junctionIterator.hasNext()) {
            final JigsawJunction junction = this.junctionIterator.next();
            this.organellium$include(junction.getSourceX() - 12L, junction.getSourceGroundY() - 12L,
                    junction.getSourceZ() - 12L, junction.getSourceX() + 12L,
                    junction.getSourceGroundY() + 12L, junction.getSourceZ() + 12L);
        }
        this.junctionIterator.back(Integer.MAX_VALUE);
        this.organellium$bounded = true;
    }

    @Override
    public boolean organellium$zeroIn(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        if (!this.organellium$bounded) {
            return false;
        }
        return maxX < this.organellium$minX || minX > this.organellium$maxX
                || maxY < this.organellium$minY || minY > this.organellium$maxY
                || maxZ < this.organellium$minZ || minZ > this.organellium$maxZ;
    }

    @Inject(method = "compute", at = @At("HEAD"), cancellable = true)
    private void organellium$outsideBounds(DensityFunction.FunctionContext context,
                                           CallbackInfoReturnable<Double> cir) {
        if (!this.organellium$bounded || !organellium$onlyVanillaTerms()) {
            return;
        }
        final int x = context.blockX();
        final int y = context.blockY();
        final int z = context.blockZ();
        if (x < this.organellium$minX || x > this.organellium$maxX
                || y < this.organellium$minY || y > this.organellium$maxY
                || z < this.organellium$minZ || z > this.organellium$maxZ) {
            cir.setReturnValue(0.0D);
        }
    }

    @Unique
    private void organellium$include(long minX, long minY, long minZ, long maxX, long maxY, long maxZ) {
        // Clamp a int: las piezas pueden venir con valores extremos y el AABB se satura a proposito.
        this.organellium$minX = (int) Math.max(Integer.MIN_VALUE, Math.min(this.organellium$minX, minX));
        this.organellium$minY = (int) Math.max(Integer.MIN_VALUE, Math.min(this.organellium$minY, minY));
        this.organellium$minZ = (int) Math.max(Integer.MIN_VALUE, Math.min(this.organellium$minZ, minZ));
        this.organellium$maxX = (int) Math.min(Integer.MAX_VALUE, Math.max(this.organellium$maxX, maxX));
        this.organellium$maxY = (int) Math.min(Integer.MAX_VALUE, Math.max(this.organellium$maxY, maxY));
        this.organellium$maxZ = (int) Math.min(Integer.MAX_VALUE, Math.max(this.organellium$maxZ, maxZ));
    }

    /**
     * true si todos los terminos del beardifier son vanilla o nuestros. Cualquier OTRO mixin sobre
     * `Beardifier` invalida el AABB => se devuelve false y no se acota nada.
     *
     * Usa `@MixinMerged` (la anotacion que Mixin deja en los metodos que fusiona), igual que
     * FastChunkGen. Ante cualquier error => false (lado seguro).
     */
    @Unique
    private static boolean organellium$onlyVanillaTerms() {
        Boolean cached = organellium$onlyVanilla;
        if (cached != null) {
            return cached;
        }
        boolean only = true;
        try {
            final Set<String> own = new HashSet<>();
            for (Class<?> type : Beardifier.class.getInterfaces()) {
                own.add(type.getName());
            }
            for (Method method : Beardifier.class.getDeclaredMethods()) {
                final MixinMerged merged = method.getAnnotation(MixinMerged.class);
                if (merged != null && !merged.mixin().startsWith("team.visceral.organellium.")
                        && !own.contains(merged.mixin())) {
                    only = false;
                    break;
                }
            }
        } catch (Throwable t) {
            only = false;
        }
        organellium$onlyVanilla = only;
        return only;
    }
}
