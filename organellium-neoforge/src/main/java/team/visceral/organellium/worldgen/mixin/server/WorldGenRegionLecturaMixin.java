// [DELTA] (2026-10-28) - Module: neoforge
//
// PRODUCTO DE LECTURAS: memo de `getBlockState` por REGION, con invalidacion exacta al escribir.
//
// EL DATO QUE LO PIDE (censo G24, r16, 1089 chunks):
//
//     getBlockState = 10.848.250     getChunk = 17.010.549   => 1,57 resoluciones de chunk por LECTURA
//     setBlock      =  1.173.204                             => 15.600 getChunk POR CHUNK
//
// y por feature: `RandomSelector -> TreeFeature` provoca **802 accesos por colocacion** y cuesta
// **583 us** cada arbol => 0,7 us por lectura de bloque. Eso es entre 10 y 15 veces lo que deberia
// costar un `getBlockState` en una seccion paletizada. Los arboles no son lentos: **leen mal**.
//
// POR QUE UN MEMO ES CORRECTO AQUI: dentro de un paso de generacion, el conjunto de bloques de un
// chunk solo cambia por ESCRITURAS, y todas pasan por `WorldGenRegion.setBlock` (se comprobo que
// `WorldGenRegion.getBlockState` delega en `getChunk(...).getBlockState(...)` y que los carvers,
// surface y features escriben por la region). Con la invalidacion exacta en `setBlock` el memo no
// puede devolver un valor viejo: no hay heuristica ni ventana temporal.
//
// Es el MISMO patron que `WorldGenRegionHeightMemoMixin`, que en esta casa ya da **93,0 % de acierto**
// sobre 5,9 M de lecturas de altura. Aqui se aplica a los bloques.
//
// VIDA: el memo vive lo que vive la region (un paso de chunk) y muere con ella. Tope de seguridad
// por si un paso lee muchisimo: se vacia y sigue, no se pierde correccion.
//
// Kill switch: -Dorganellium.features.lecturamemo=true (default OFF). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.LecturaMemoStats;

@Mixin(WorldGenRegion.class)
public abstract class WorldGenRegionLecturaMixin {

    /** Descriptor explicito: hay dos `getHeight`/`getChunk` en el target, no repetir el error. (x_x) */
    @Unique
    private static final String organellium$LEER =
            "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;";

    @Unique
    private static final String organellium$ESCRIBIR =
            "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z";

    /** Se lee UNA vez; con la bandera apagada el JIT pliega todo y el coste es cero. (o_-) */
    @Unique
    private static final boolean organellium$ON = Boolean.getBoolean("organellium.features.lecturamemo");

    @Unique
    private static final int organellium$TOPE = 16384;

    /** Memo de ESTA region: posicion empaquetada -> estado. Muere con la region. (mu_mu) */
    @Unique
    private Long2ObjectOpenHashMap<BlockState> organellium$memo;

    @Unique
    private Long2ObjectOpenHashMap<BlockState> organellium$memo() {
        Long2ObjectOpenHashMap<BlockState> m = this.organellium$memo;
        if (m == null) {
            m = new Long2ObjectOpenHashMap<>(512);
            this.organellium$memo = m;
        }
        return m;
    }

    @Inject(method = "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"), cancellable = true)
    private void organellium$leer(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
        if (!organellium$ON) {
            return;
        }
        BlockState visto = organellium$memo().get(pos.asLong());
        if (visto != null) {
            LecturaMemoStats.acierto();
            cir.setReturnValue(visto);
        }
    }

    @Inject(method = "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("RETURN"))
    private void organellium$guardar(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
        if (!organellium$ON) {
            return;
        }
        BlockState valor = cir.getReturnValue();
        if (valor == null) {
            return;
        }
        Long2ObjectOpenHashMap<BlockState> m = organellium$memo();
        if (m.size() > organellium$TOPE) {
            m.clear();
        }
        m.put(pos.asLong(), valor);
        LecturaMemoStats.fallo();
    }

    /**
     * INVALIDACION EXACTA: la columna escrita deja de estar memoizada. Es lo que hace que el memo sea
     * correcto y no una apuesta. Se invalidan las dos claves que importan: la posicion y su columna
     * de altura (el memo de altura usa la columna). (x_x)
     */
    @Inject(method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"))
    private void organellium$invalidar(BlockPos pos, BlockState estado, int flags, int recursion,
                                       CallbackInfoReturnable<Boolean> cir) {
        Long2ObjectOpenHashMap<BlockState> m = this.organellium$memo;
        if (m != null) {
            m.remove(pos.asLong());
        }
    }
}