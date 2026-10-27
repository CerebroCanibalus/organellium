// [DELTA] Organellium (2026-10-18) - Module: worldgen/mixin/server/fastnoise
//
// EL SALTEO: salta celdas que las cotas PRUEBAN uniformes, en vez de evaluarlas.
// ORIGEN: FastChunkGen (Misanthropy) / C2ME (ishland), MIT. Flag: `organellium.fill.cellbounds`.
//
// QUE EVITA: `selectCellYZ` hace `for (CacheAllInCell c : cellCaches) c.noiseFiller.fillArray(...)` y
// ese `noiseFiller` es el ARBOL ENTERO => evalua la densidad punto por punto, una vez por celda.
// Medido: **22,0% del fill**. Medido con la sonda: **82,4% de las celdas tienen veredicto**
// (60,4% aire + 22,0% solido) => el techo del ahorro es grande.
//
// ⊘ SIN `@Overwrite` DE `doFill` (a diferencia del original): vanilla filtra `if (blockstate != AIR)`
// en su propio loop. Devolviendo AIRE desde `getInterpolatedState()` en la celda salteada, la celda no
// escribe NADA y los heightmaps quedan intactos, sin tocar el loop de fill.
//
// ★ LANDMINE #1 - LOS CONTADORES. `CacheOnce` y `CacheAllInCell` KEYEAN en `interpolationCounter` y
// `arrayInterpolationCounter` (extract, NoiseChunk.java:562-586). Si el salteo no los avanza EXACTAMENTE
// como vanilla, los caches devuelven el valor de OTRA celda: **corrupcion silenciosa** (plausible, sin
// crash). Vanilla en `selectCellYZ`: `arrayInterpolationCounter += 2` y, por bloque,
// `interpolationCounter++` en `updateForZ` => una celda de width*width*height bloques aporta
// `width*width*height`. Por eso se replica `width*width*height` de una.
//
// Solo se saltea el modo AIRE, y ADEMAS con la prueba del acuifero (`allHighAir`): densidad negativa
// = aire por densidad, pero bajo el nivel freatico el acuifero puede meter AGUA. El modo SOLID existe
// en el original pero NO se implementa aca: necesita el chequeo de vetas (sin el, escribiria piedra
// donde vanilla pone mena) (o_O)
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Aquifer;
import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.blending.Blender;
import net.minecraft.world.level.levelgen.material.MaterialRuleList;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.cellbounds.CellBounds;
import team.visceral.organellium.worldgen.cellbounds.CellBoundsTelemetry;
import team.visceral.organellium.worldgen.cellbounds.ICacheAllInCell;
import team.visceral.organellium.worldgen.cellbounds.IHighAir;

import java.util.List;

@Mixin(NoiseChunk.class)
public abstract class CellBoundsSkipMixin implements team.visceral.organellium.worldgen.cellbounds.ICellSortState {

    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.fill.cellbounds", "false"));

    /**
     * Kill-switch del modo SOLID, SEPARADO del resto. Escribe `defaultBlock` directo en celdas
     * profundas: si su chequeo de vetas falla, no quiero perder la ganancia del modo AIR, que ya tiene
     * paridad bit-exacta. Default FALSE hasta que el gate lo valide.
     */
    @Unique
    private static final boolean ORGANELLIUM$SOLID =
            Boolean.parseBoolean(System.getProperty("organellium.fill.cellbounds.solid", "false"));

    @Shadow @Final private List<?> cellCaches;
    @Shadow @Final private NoiseChunk.BlockStateFiller blockStateRule;
    @Shadow @Final private Blender blender;
    @Shadow private int cellWidth;
    @Shadow private int cellHeight;
    @Shadow private int cellNoiseMinY;
    @Shadow private int firstCellZ;
    @Shadow private int cellStartBlockX;
    @Shadow private int cellStartBlockY;
    @Shadow private int cellStartBlockZ;
    @Shadow private boolean fillingCell;
    @Shadow private long interpolationCounter;
    @Shadow private long arrayInterpolationCounter;

    @Shadow
    public abstract Aquifer aquifer();

    @Unique private CellBounds.Node[] organellium$bounds;
    /** true mientras se recorre una celda salteada: `getInterpolatedState` devuelve AIRE. */
    @Unique private boolean organellium$skipping;
    /** Modo de la celda actual: NORMAL / AIR / SOLID. Lo consume `doFill` (mixin aparte). */
    @Unique private int organellium$cellMode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.NORMAL;

    @Override
    public int organellium$cellMode() {
        return this.organellium$cellMode;
    }

    @Override
    public void organellium$setCellMode(int mode) {
        this.organellium$cellMode = mode;
    }

    /** Lo fija `doFill` ANTES de recorrer las celdas: no se puede deducir desde el `NoiseChunk`. */
    @Unique private boolean organellium$solidAllowed;

    @Override
    public boolean organellium$solidAllowed() {
        return this.organellium$solidAllowed;
    }

    @Override
    public void organellium$setSolidAllowed(boolean allowed) {
        this.organellium$solidAllowed = allowed;
    }

    // =========================================================================
    // MAQUINARIA DE VETAS (solo para el modo SOLID)
    // =========================================================================
    // Escribir `defaultBlock` en una celda solida es correcto SOLO si no hay veta de mineral. Estas
    // capturas y `organellium$veinsAbsent` son las que lo garantizan. Todo con `require = 0` y
    // fallando hacia NO saltear: si algo no esta, no se saltea.

    @Unique private NoiseChunk.BlockStateFiller organellium$aquiferFiller;
    @Unique private NoiseChunk.BlockStateFiller organellium$veinFiller;
    @Unique private DensityFunction organellium$veinToggle;
    @Unique private team.visceral.organellium.worldgen.cellbounds.INoiseInterpolator organellium$veinCorners;
    @Unique private boolean organellium$veins;
    @Unique private boolean organellium$canSkip;

    /** Umbral de `OreVeinifier.VEININESS_THRESHOLD` (0.4F) con margen de float. */
    @Unique private static final double ORGANELLIUM$VEIN_THRESHOLD = 0.399999D;
    @Unique private static final int ORGANELLIUM$COPPER_MIN_Y = 0, ORGANELLIUM$COPPER_MAX_Y = 50;
    @Unique private static final int ORGANELLIUM$IRON_MIN_Y = -60, ORGANELLIUM$IRON_MAX_Y = -8;

    @ModifyArg(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lcom/google/common/collect/ImmutableList$Builder;add(Ljava/lang/Object;)"
                            + "Lcom/google/common/collect/ImmutableList$Builder;",
                    ordinal = 0, remap = false))
    private Object organellium$captureAquiferFiller(Object filler) {
        this.organellium$aquiferFiller = (NoiseChunk.BlockStateFiller) filler;
        return filler;
    }

    @ModifyArg(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/OreVeinifier;create("
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;)"
                            + "Lnet/minecraft/world/level/levelgen/NoiseChunk$BlockStateFiller;"),
            index = 0, require = 0)
    private DensityFunction organellium$captureVeinToggle(DensityFunction veinToggle) {
        this.organellium$veinToggle = veinToggle;
        return veinToggle;
    }

    @com.llamalad7.mixinextras.injector.ModifyExpressionValue(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/OreVeinifier;create("
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"
                            + "Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;)"
                            + "Lnet/minecraft/world/level/levelgen/NoiseChunk$BlockStateFiller;"),
            require = 0)
    private NoiseChunk.BlockStateFiller organellium$captureVeinFiller(NoiseChunk.BlockStateFiller filler) {
        this.organellium$veinFiller = filler;
        return filler;
    }

    /**
     * Decide si se PUEDE saltear en este chunk, mirando la lista de reglas de material. Va en el
     * RETURN del ctor: la lista ya esta armada y no cambia.
     *
     * GATEA LOS DOS MODOS, no solo SOLID: una regla de material de otro mod podria poner un bloque en
     * una celda que nosotros probamos "aire". Si la lista no es EXACTAMENTE la vanilla, no se saltea
     * nada (conservador, y es lo que ya valido el gate de paridad con la lista vanilla).
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$computeSkipGate(CallbackInfo ci) {
        if (!(this.blockStateRule instanceof MaterialRuleList rules)) {
            return;
        }
        final java.util.List<NoiseChunk.BlockStateFiller> list = rules.materialRuleList();
        final boolean aquiferOnly = list.size() == 1 && list.get(0) == this.organellium$aquiferFiller;
        final boolean withVeins = list.size() == 2 && list.get(0) == this.organellium$aquiferFiller
                && list.get(1) == this.organellium$veinFiller;
        this.organellium$canSkip = aquiferOnly || withVeins;
        this.organellium$veins = withVeins;
        this.organellium$veinCorners = this.organellium$veinToggle instanceof NoiseChunk.NoiseInterpolator interpolator
                ? (team.visceral.organellium.worldgen.cellbounds.INoiseInterpolator) interpolator : null;
    }

    /**
     * true si NINGUNA veta puede aparecer en la celda. Espejo de la logica de `OreVeinifier.compute`:
     * el SIGNO del toggle decide el tipo (positivo => cobre, negativo => hierro) y el umbral decide si
     * hay veta. Se leen las esquinas YA CALCULADAS del interpolador, no se evalua nada.
     */
    @Unique
    private boolean organellium$veinsAbsent(int cellY, int cellZ, int minY) {
        if (!this.organellium$veins) {
            return true;
        }
        final int maxY = minY + this.cellHeight - 1;
        final boolean inCopper = maxY >= ORGANELLIUM$COPPER_MIN_Y && minY <= ORGANELLIUM$COPPER_MAX_Y;
        final boolean inIron = maxY >= ORGANELLIUM$IRON_MIN_Y && minY <= ORGANELLIUM$IRON_MAX_Y;
        if (!inCopper && !inIron) {
            return true; // la celda esta fuera de los dos rangos de veta
        }
        if (this.organellium$veinCorners == null) {
            return false; // hay vetas en juego y no pudimos leerlas: NO saltear
        }
        final double[][] slice0 = this.organellium$veinCorners.organellium$slice0();
        final double[][] slice1 = this.organellium$veinCorners.organellium$slice1();
        if (slice0 == null || slice1 == null) {
            return false;
        }
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        for (int dz = 0; dz <= 1; dz++) {
            for (int dy = 0; dy <= 1; dy++) {
                if (cellZ + dz >= slice0.length || cellY + dy >= slice0[cellZ + dz].length
                        || cellZ + dz >= slice1.length || cellY + dy >= slice1[cellZ + dz].length) {
                    return false;
                }
                final double a = slice0[cellZ + dz][cellY + dy];
                final double b = slice1[cellZ + dz][cellY + dy];
                if (Double.isNaN(a) || Double.isNaN(b)) {
                    return false;
                }
                min = Math.min(min, Math.min(a, b));
                max = Math.max(max, Math.max(a, b));
            }
        }
        if (Math.max(Math.abs(min), Math.abs(max)) < ORGANELLIUM$VEIN_THRESHOLD) {
            return true; // el toggle nunca alcanza el umbral => sin veta
        }
        if (min > 1.0E-6D) {
            return !inCopper; // el toggle es positivo en toda la celda => solo cobre, y no es cobre
        }
        if (max < -1.0E-6D) {
            return !inIron; // negativo en toda la celda => solo hierro, y no es hierro
        }
        return false; // el signo CAMBIA dentro de la celda => puede haber cualquiera de las dos
    }

    @Inject(method = "initializeForFirstCellX", at = @At("HEAD"))
    private void organellium$compile(CallbackInfo ci) {
        if (!ORGANELLIUM$ENABLED) {
            this.organellium$bounds = null;
            return;
        }
        final List<?> caches = this.cellCaches;
        if (caches == null || caches.isEmpty()) {
            this.organellium$bounds = null;
            return;
        }
        final boolean emptyBlender = this.blender == Blender.empty();
        final CellBounds.Node[] nodes = new CellBounds.Node[caches.size()];
        for (int i = 0; i < caches.size(); i++) {
            if (caches.get(i) instanceof ICacheAllInCell accessor) {
                nodes[i] = CellBounds.compile(accessor.organellium$noiseFiller(),
                        this.cellWidth, this.cellHeight, emptyBlender);
            }
        }
        this.organellium$bounds = nodes;
        // Reporte periodico desde ACÁ (una vez por chunk): los contadores del salteo viven en la
        // telemetria, pero si nadie la manda a imprimir el numero nunca aparece — y "paridad perfecta"
        // es igual de consistente con "salteo 60%" que con "no salteo NADA".
        CellBoundsTelemetry.maybeReport();
    }

    @Inject(method = "selectCellYZ", at = @At("HEAD"), cancellable = true)
    private void organellium$skipCell(int cellY, int cellZ, CallbackInfo ci) {
        this.organellium$skipping = false;
        this.organellium$cellMode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.NORMAL;
        final CellBounds.Node[] nodes = this.organellium$bounds;
        if (nodes == null || nodes.length == 0) {
            return;
        }
        CellBoundsTelemetry.skipAttempted();
        // La lista de reglas de material tiene que ser EXACTAMENTE la vanilla: gatea los DOS modos.
        // Una regla de otro mod podria poner un bloque en una celda que probamos "aire".
        if (!this.organellium$canSkip) {
            return;
        }

        final int minY = (cellY + this.cellNoiseMinY) * this.cellHeight;
        final int minZ = (this.firstCellZ + cellZ) * this.cellWidth;
        final int minX = this.cellStartBlockX;

        // Se evaluan TODOS los caches primero y se decide despues: si se cortara al primer no-aire, el
        // modo SOLID nunca se alcanzaria. AND sobre todos: uno desconocido y su `values` quedaria con
        // datos de otra celda.
        boolean allAir = true;
        boolean allSolid = true;
        for (final CellBounds.Node node : nodes) {
            if (node == null) {
                return;
            }
            node.eval(cellY, cellZ, minX, minY, minZ);
            if (node.hi >= -CellBounds.MARGIN) {
                allAir = false;
            }
            if (node.lo <= CellBounds.MARGIN) {
                allSolid = false;
            }
        }

        final Aquifer aquifer = this.aquifer();
        int mode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.NORMAL;

        if (allAir) {
            // Densidad negativa en TODA la celda. NO alcanza: bajo el nivel freatico el acuifero puede
            // meter AGUA. `allHighAir` es la prueba.
            if (aquifer instanceof IHighAir high
                    && high.organellium$allHighAir(minX, minY, minZ, this.cellWidth, this.cellHeight)) {
                high.organellium$skippedCell(false, minX + this.cellWidth - 1, minY, minZ + this.cellWidth - 1);
                mode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.AIR;
            }
        } else if (allSolid && this.organellium$solidAllowed && ORGANELLIUM$SOLID
                && aquifer instanceof IHighAir high && this.organellium$veinsAbsent(cellY, cellZ, minY)) {
            // Densidad positiva en TODA la celda => el acuifero devuelve null por bloque (defaultBlock).
            // Y sin vetas: sin ese chequeo se escribiria piedra donde vanilla pone mena.
            high.organellium$skippedCell(true, minX + this.cellWidth - 1, minY, minZ + this.cellWidth - 1);
            mode = team.visceral.organellium.worldgen.cellbounds.ICellSortState.SOLID;
        }

        if (mode == team.visceral.organellium.worldgen.cellbounds.ICellSortState.NORMAL) {
            return;
        }

        // ---- SALTEAR: replicar EXACTAMENTE el estado que vanilla deja en selectCellYZ ----
        this.fillingCell = true;
        this.cellStartBlockY = minY;
        this.cellStartBlockZ = minZ;
        this.arrayInterpolationCounter += 2;                                   // vanilla: ++ antes y despues
        this.interpolationCounter += (long) this.cellWidth * this.cellWidth * this.cellHeight;
        this.fillingCell = false;

        this.organellium$skipping = mode == team.visceral.organellium.worldgen.cellbounds.ICellSortState.AIR;
        this.organellium$cellMode = mode;
        CellBoundsTelemetry.skipDone();
        ci.cancel();
    }

    /**
     * La celda salteada se reporta como AIRE. Vanilla filtra `if (state != AIR)` => no escribe nada y
     * los heightmaps quedan intactos. No hace falta tocar el loop de fill.
     */
    @Inject(method = "getInterpolatedState", at = @At("HEAD"), cancellable = true)
    private void organellium$airForSkipped(CallbackInfoReturnable<BlockState> cir) {
        if (this.organellium$skipping) {
            cir.setReturnValue(Blocks.AIR.defaultBlockState());
        }
    }
}
