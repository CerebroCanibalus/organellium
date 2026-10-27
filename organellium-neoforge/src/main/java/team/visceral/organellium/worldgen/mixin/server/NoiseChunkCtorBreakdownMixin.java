// [DELTA] Breakdown de la CREACION del NoiseChunk (2026-10-17) - Module: neoforge
//
// POR QUE: G0 descompuso el paso BIOMES y encontro que **crear el NoiseChunk es el 42%** de su
// costo (~15ms por chunk), y la atribucion por hilo confirmo que `init_biomes` es el mayor grupo
// de CPU del pregen (~2.5 cores de 10). Falta saber QUE dentro de la creacion pesa.
//
// El constructor de NoiseChunk hace, entre otras cosas:
//     NoiseRouter noiserouter1 = noiserouter.mapAll(this::wrap);        // L139 del extract
//     this.blockStateRule = new MaterialRuleList(builder.build());      // L152-158
//
// Este mixin cronometra SOLO el `mapAll` del ctor. El contador es EXACTO como contador de
// creaciones porque el ctor llama a mapAll exactamente una vez.
//
// FIRMAS VERIFICADAS con javap sobre neoforge-21.1.61-merged.jar (no de memoria):
//   public NoiseChunk(int, RandomState, int, int, NoiseSettings, DensityFunctions$BeardifierOrMarker,
//                     NoiseGeneratorSettings, Aquifer$FluidPicker, Blender);
//   public NoiseRouter NoiseRouter.mapAll(DensityFunction$Visitor);
//
// Gate: -Dorganellium.stepwork.c=true  (default OFF; con OFF no hay overhead salvo el par de
// System.nanoTime, que en el ctor ocurre 1.26 veces por chunk: irrelevante).

package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.levelgen.DensityFunction;
import net.minecraft.world.level.levelgen.NoiseChunk;
import net.minecraft.world.level.levelgen.NoiseRouter;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(NoiseChunk.class)
public abstract class NoiseChunkCtorBreakdownMixin {

    private static final boolean ENABLED = Boolean.getBoolean("organellium.stepwork.c");

    private static final java.util.concurrent.atomic.LongAdder MAPALL_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder CREATIONS =
            new java.util.concurrent.atomic.LongAdder();
    @Unique
    private static final java.util.concurrent.atomic.AtomicBoolean TRACE =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final org.slf4j.Logger LOGGER =
            org.slf4j.LoggerFactory.getLogger("Organellium/NoiseChunkCtor");

    @Redirect(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/NoiseRouter;mapAll("
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)"
                            + "Lnet/minecraft/world/level/levelgen/NoiseRouter;"))
    private NoiseRouter organellium$timeCtorMapAll(NoiseRouter router, DensityFunction.Visitor visitor) {
        if (!ENABLED) {
            return router.mapAll(visitor); // camino vanilla exacto
        }
        if (!TRACE.getAndSet(true)) {
            LOGGER.info("[NoiseChunkCtor] handler del ctor CORRIENDO (stepwork.c={})"
                            + "  <- si esto no aparece, el mixin no se aplico", ENABLED);
        }
        long t0 = System.nanoTime();
        NoiseRouter out = router.mapAll(visitor);
        MAPALL_NS.add(System.nanoTime() - t0);
        CREATIONS.increment();
        long n = CREATIONS.sum();
        if ((n & 127L) == 0L) {
            double ms = MAPALL_NS.sum() / 1e6;
            LOGGER.info("[NoiseChunkCtor] {} creacion(es) | mapAll del router: total={}ms media={}ms"
                            + "  <- creaciones EXACTAS (el ctor llama mapAll 1 vez)",
                    n, String.format(java.util.Locale.ROOT, "%.1f", ms),
                    String.format(java.util.Locale.ROOT, "%.3f", ms / n));
        }
        return out;
    }

    // ==== QUIEN CREA EL NoiseChunk, y donde (2026-10-17) ====
    // Hecho medido: se crea ~2 veces por chunk. Para saber POR QUE, se registra cada creacion con
    // su (x,z) de celda, el PRIMER frame de afuera de NoiseChunk (el llamador real) y el hilo.
    // Al final, el histograma dice si los duplicados son el MISMO (x,z) por dos caminos.
    // Los params 3 y 4 del ctor son la X y la Z de la celda (verificado en el extract:
    //   new NoiseChunk(1, randomState, j2, k2, settings, ...) con j2/k2 = cellStartBlockX/Z).
    private static final java.util.concurrent.ConcurrentHashMap<Long, Integer> PER_POS =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static final java.util.concurrent.ConcurrentHashMap<String, Integer> PER_CALLER =
            new java.util.concurrent.ConcurrentHashMap<>();

    @org.spongepowered.asm.mixin.injection.Inject(method = "<init>", at = @At("HEAD"))
    private static void organellium$auditCreation(int cellCount,
                                           net.minecraft.world.level.levelgen.RandomState randomState,
                                           int cellStartBlockX, int cellStartBlockZ,
                                           net.minecraft.world.level.levelgen.NoiseSettings noiseSettings,
                                           net.minecraft.world.level.levelgen.DensityFunctions.BeardifierOrMarker beardifier,
                                           net.minecraft.world.level.levelgen.NoiseGeneratorSettings settings,
                                           net.minecraft.world.level.levelgen.Aquifer.FluidPicker fluidPicker,
                                           net.minecraft.world.level.levelgen.blending.Blender blender,
                                           org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        // OJO: un constructor devuelve void -> CallbackInfo, NO CallbackInfoReturnable.
        if (!ENABLED) {
            return;
        }
        long key = ((long) cellStartBlockX << 32) | (cellStartBlockZ & 0xFFFFFFFFL);
        PER_POS.merge(key, 1, Integer::sum);
        String caller = "?";
        try {
            caller = java.lang.StackWalker.getInstance().walk(s -> s
                    .map(java.lang.StackWalker.StackFrame::getClassName)
                    .filter(c -> !c.startsWith("net.minecraft.world.level.levelgen.NoiseChunk")
                            && !c.startsWith("team.visceral.organellium"))
                    .findFirst().orElse("?"));
        } catch (Throwable ignored) {
        }
        PER_CALLER.merge(caller, 1, Integer::sum);
    }

    // ==== Resto del ctor (2026-10-17): Aquifer.create + el SEGUNDO mapAll ====
    // Firmas verificadas con javap:
    //   public static Aquifer Aquifer.create(NoiseChunk, ChunkPos, NoiseRouter, PositionalRandomFactory, int, int, Aquifer$FluidPicker)
    //   public abstract DensityFunction DensityFunction.mapAll(DensityFunction$Visitor)
    // OreVeinifier.create NO se mide: es `protected` y un @Redirect tiene que poder llamarlo.
    private static final java.util.concurrent.atomic.LongAdder AQUIFER_NS =
            new java.util.concurrent.atomic.LongAdder();
    private static final java.util.concurrent.atomic.LongAdder DENSITY_MAPALL_NS =
            new java.util.concurrent.atomic.LongAdder();

    @Redirect(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/Aquifer;create("
                            + "Lnet/minecraft/world/level/levelgen/NoiseChunk;Lnet/minecraft/world/level/ChunkPos;"
                            + "Lnet/minecraft/world/level/levelgen/NoiseRouter;"
                            + "Lnet/minecraft/world/level/levelgen/PositionalRandomFactory;II"
                            + "Lnet/minecraft/world/level/levelgen/Aquifer$FluidPicker;)"
                            + "Lnet/minecraft/world/level/levelgen/Aquifer;"))
    private static net.minecraft.world.level.levelgen.Aquifer organellium$timeAquifer(
            NoiseChunk noiseChunk, net.minecraft.world.level.ChunkPos pos, NoiseRouter router,
            net.minecraft.world.level.levelgen.PositionalRandomFactory randomFactory,
            int minY, int height, net.minecraft.world.level.levelgen.Aquifer.FluidPicker picker) {
        long t0 = System.nanoTime();
        net.minecraft.world.level.levelgen.Aquifer out =
                net.minecraft.world.level.levelgen.Aquifer.create(noiseChunk, pos, router, randomFactory, minY, height, picker);
        if (ENABLED) {
            AQUIFER_NS.add(System.nanoTime() - t0);
        }
        return out;
    }

    @Redirect(method = "<init>",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/levelgen/DensityFunction;mapAll("
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction$Visitor;)"
                            + "Lnet/minecraft/world/level/levelgen/DensityFunction;"))
    private DensityFunction organellium$timeDensityMapAll(DensityFunction function, DensityFunction.Visitor visitor) {
        long t0 = System.nanoTime();
        DensityFunction out = function.mapAll(visitor);
        if (ENABLED) {
            DENSITY_MAPALL_NS.add(System.nanoTime() - t0);
        }
        return out;
    }

    private static final java.util.concurrent.atomic.AtomicBoolean TRACE2 =
            new java.util.concurrent.atomic.AtomicBoolean();

    @org.spongepowered.asm.mixin.injection.Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$reportCtor(int cellCount, net.minecraft.world.level.levelgen.RandomState randomState,
                                        int cellStartBlockX, int cellStartBlockZ,
                                        net.minecraft.world.level.levelgen.NoiseSettings noiseSettings,
                                        net.minecraft.world.level.levelgen.DensityFunctions.BeardifierOrMarker beardifier,
                                        net.minecraft.world.level.levelgen.NoiseGeneratorSettings settings,
                                        net.minecraft.world.level.levelgen.Aquifer.FluidPicker fluidPicker,
                                        net.minecraft.world.level.levelgen.blending.Blender blender,
                                        org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (!ENABLED) {
            return;
        }
        if (!TRACE2.getAndSet(true)) {
            LOGGER.info("[NoiseChunkCtor] reporte del ctor activo (stepwork.c=true)");
        }
        long n = CREATIONS.sum();
        if (n == 0 || (n % 256L) != 0L) {
            return;
        }
        double total = MAPALL_NS.sum() / 1e6;
        double aquif = AQUIFER_NS.sum() / 1e6;
        double dens = DENSITY_MAPALL_NS.sum() / 1e6;
        LOGGER.info("[NoiseChunkCtor] {} creaciones | por creacion: router.mapAll={}ms  density.mapAll={}ms"
                        + "  Aquifer.create={}ms   (el resto del ctor = el residual)",
                n,
                String.format(java.util.Locale.ROOT, "%.2f", total / n),
                String.format(java.util.Locale.ROOT, "%.2f", dens / n),
                String.format(java.util.Locale.ROOT, "%.2f", aquif / n));
    }
    @org.spongepowered.asm.mixin.injection.Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$auditReport(int cellCount, net.minecraft.world.level.levelgen.RandomState randomState,
                                         int cellStartBlockX, int cellStartBlockZ,
                                         net.minecraft.world.level.levelgen.NoiseSettings noiseSettings,
                                         net.minecraft.world.level.levelgen.DensityFunctions.BeardifierOrMarker beardifier,
                                         net.minecraft.world.level.levelgen.NoiseGeneratorSettings settings,
                                         net.minecraft.world.level.levelgen.Aquifer.FluidPicker fluidPicker,
                                         net.minecraft.world.level.levelgen.blending.Blender blender,
                                         org.spongepowered.asm.mixin.injection.callback.CallbackInfo ci) {
        if (!ENABLED) {
            return;
        }
        long n = CREATIONS.sum();
        if (n == 0 || (n % 256L) != 0L) {
            return;
        }
        java.util.Map<Integer, Integer> hist = new java.util.TreeMap<>();
        for (int v : PER_POS.values()) {
            hist.merge(v, 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder();
        for (java.util.Map.Entry<Integer, Integer> e : hist.entrySet()) {
            sb.append(e.getKey()).append("x:").append(e.getValue()).append("pos  ");
        }
        LOGGER.info("[NoiseChunkCreat] {} creaciones sobre {} posiciones distintas | {}", n, PER_POS.size(), sb);
        java.util.List<java.util.Map.Entry<String, Integer>> top = new java.util.ArrayList<>(PER_CALLER.entrySet());
        top.sort((p, q) -> Integer.compare(q.getValue(), p.getValue()));
        for (int i = 0; i < Math.min(5, top.size()); i++) {
            LOGGER.info("[NoiseChunkCreat]   llamador #{}: {} x{}", i + 1, top.get(i).getKey(), top.get(i).getValue());
        }
    }
}
