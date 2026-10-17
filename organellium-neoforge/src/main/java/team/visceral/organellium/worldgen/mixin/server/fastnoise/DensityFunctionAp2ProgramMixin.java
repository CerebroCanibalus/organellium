// [DELTA] Organellium (2026-10-18) - Module: worldgen/fastnoise
//
// F1c: engancha el EVALUADOR PLANO (DfCpuProgram) al arbol de densidad.
//
// POR QUE EN EL NODO RAIZ (Ap2):
// El eval por bloque es `NoiseChunk.getInterpolatedState()` -> `blockStateRule.calculate(this)` ->
// la lambda del ctor -> `aquifer.computeSubstance(ctx, densityfunction.compute(ctx))`. La densidad
// esta CAPTURADA dentro de esa lambda (no hay campo al que llegar), asi que el unico punto de
// intercepcion posible es el `compute` de la RAIZ del arbol envuelto, que es
// `DensityFunctions.add(router.finalDensity(), BeardifierMarker)` = un `Ap2` con type=ADD
// (ver `NoiseChunk` ctor, linea ~150 del extract).
//
// POR QUE `@Inject` HEAD + cancellable Y NO `@Overwrite`:
// la regla del proyecto es no pisar metodos vanilla cuando hay punto de inyeccion. Aca hay uno.
// El costo es el boxing del `Double` de setReturnValue (el JIT lo suele eliminar; si no, son unos
// pocos ns contra los ~300 ns/bloque que ahorra el programa).
//
// POR QUE COMPILA UNA SOLA VEZ Y POR CHUNK:
// el arbol envuelto (con sus interpoladores y caches) es por `NoiseChunk`, o sea por chunk. El
// primer `compute` de la raiz compila; los nodos internos nunca vuelven a llamarse porque el
// programa los reemplaza. Si la compilacion no sirve, se marca FAILED y el camino queda vanilla.
//
// GATING: `organellium.df.cpuprogram` (default FALSE) + entrada en MixinPlugin.FLAG_GATED_MIXINS
// (sin esa entrada el plugin desactiva el mixin con "No rules matched mixin").
package team.visceral.organellium.worldgen.mixin.server.fastnoise;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.DensityFunctions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import team.visceral.organellium.worldgen.fastnoise.DfCpuProgram;

import java.util.concurrent.atomic.AtomicLong;

@Mixin(DensityFunctions.Ap2.class)
public abstract class DensityFunctionAp2ProgramMixin {

    /** Se lee UNA vez: el JIT pliega el flag => costo cero cuando esta apagado. */
    @Unique
    private static final boolean ORGANELLIUM$ENABLED =
            Boolean.parseBoolean(System.getProperty("organellium.df.cpuprogram", "false"));

    @Unique
    private static final Logger ORGANELLIUM$LOGGER =
            LoggerFactory.getLogger("Organellium/DfCpuProgram");

    /** Sentinel "se intento compilar y no se pudo": evita reintentar en cada bloque. */
    @Unique
    private static final Object ORGANELLIUM$FAILED = new Object();

    /** Una sola linea de trazabilidad: sin esto, "no llego el flag" y "no disparo" son indistinguibles. */
    @Unique
    private static final AtomicLong ORGANELLIUM$COMPILED = new AtomicLong();
    @Unique
    private static final AtomicLong ORGANELLIUM$NODES = new AtomicLong();

    @Unique
    private Object organellium$program;

    @Unique
    private double[] organellium$slots;

    @Inject(method = "compute", at = @At("HEAD"), cancellable = true)
    private void organellium$useCpuProgram(DensityFunction.FunctionContext ctx,
                                           CallbackInfoReturnable<Double> cir) {
        if (!ORGANELLIUM$ENABLED) {
            return;
        }
        Object p = this.organellium$program;
        if (p == null) {
            DfCpuProgram prog = DfCpuProgram.compile((DensityFunction) (Object) this);
            if (prog == null) {
                p = ORGANELLIUM$FAILED;
            } else {
                p = prog;
                this.organellium$slots = DfCpuProgram.newScratch(prog.nodeCount());
                long n = ORGANELLIUM$COMPILED.incrementAndGet();
                ORGANELLIUM$NODES.addAndGet(prog.nodeCount());
                if (n == 1L || (n & 255L) == 0L) {
                    ORGANELLIUM$LOGGER.info("[DfCpuProgram] compilado #{}: nodos={} hojas={} (media nodos={})",
                            n, prog.nodeCount(), prog.leafCount(),
                            String.format(java.util.Locale.ROOT, "%.1f",
                                    (double) ORGANELLIUM$NODES.get() / n));
                }
            }
            this.organellium$program = p;
        }
        if (p == ORGANELLIUM$FAILED) {
            return;
        }
        cir.setReturnValue(((DfCpuProgram) p).eval(ctx, this.organellium$slots));
    }
}
