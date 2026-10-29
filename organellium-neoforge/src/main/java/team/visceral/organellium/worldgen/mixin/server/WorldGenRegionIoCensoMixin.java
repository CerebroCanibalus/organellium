// [DELTA] (2026-10-28) - Module: neoforge
//
// S2 / arboles: contadores de I/O en WorldGenRegion (`RegionIoCenso`).
//
// DESCRIPTORES COMPLETOS, SIEMPRE: `WorldGenRegion` tiene DOS `getChunk` (con y sin ChunkStatus) y
// un `getHeight` duplicado. Un `method = "getChunk"` a secas es ambiguo y el mixin no aplica en
// silencio - ya nos costo una campana con `getHeight` (landmine del memo de altura). (x_x)
//
// Kill switch: -Dorganellium.features.iocenso=true (default OFF => el mixin ni se aplica). (o_-)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import team.visceral.organellium.worldgen.RegionIoCenso;

@Mixin(WorldGenRegion.class)
public abstract class WorldGenRegionIoCensoMixin {

    @Inject(
            method = "getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;",
            at = @At("HEAD"))
    private void organellium$leido(BlockPos pos, CallbackInfoReturnable<BlockState> cir) {
        RegionIoCenso.leido();
    }

    @Inject(
            method = "setBlock(Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/level/block/state/BlockState;II)Z",
            at = @At("HEAD"))
    private void organellium$escrito(BlockPos pos, BlockState estado, int flags, int recursion,
                                     CallbackInfoReturnable<Boolean> cir) {
        RegionIoCenso.escrito();
    }

    /** La resolucion de verdad: `getChunk(x, z, ChunkStatus, boolean)`. (o_-) */
    @Inject(
            method = "getChunk(IILnet/minecraft/world/level/chunk/status/ChunkStatus;Z)"
                    + "Lnet/minecraft/world/level/chunk/ChunkAccess;",
            at = @At("HEAD"))
    private void organellium$chunk(int x, int z,
                                   net.minecraft.world.level.chunk.status.ChunkStatus status, boolean load,
                                   CallbackInfoReturnable<ChunkAccess> cir) {
        RegionIoCenso.chunk();
    }
}