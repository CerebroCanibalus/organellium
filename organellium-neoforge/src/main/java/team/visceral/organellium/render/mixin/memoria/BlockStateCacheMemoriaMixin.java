// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA CACHE DEL ESTADO COMPARTE SUS PARTES POR CONTENIDO (ver `InternerFormas`).
//
// Se engancha al FINAL del constructor de `BlockStateBase.Cache` (clase interna, se nombra por
// `targets`): sus tres piezas pesadas ya estan calculadas y no vuelven a cambiar.
//   - `collisionShape`  : la forma de colision del estado.
//   - `occlusionShapes` : las 6 formas de oclusion (null si el bloque no ocluye).
//   - `faceSturdy`      : los 54 booleanos de caras solidas.
//
// NO se tocan `solidRender`, `lightBlock`, `propagatesSkylightDown`, `largeCollisionShape` ni
// `isCollisionShapeFullBlock`: se calcularon con el MISMO contenido, asi que siguen siendo ciertos.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.mixin.memoria;

import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.render.model.InternerFormas;

@Mixin(targets = "net.minecraft.world.level.block.state.BlockBehaviour$BlockStateBase$Cache")
public abstract class BlockStateCacheMemoriaMixin {

    @Shadow @Final @Mutable protected VoxelShape collisionShape;
    @Shadow @Final @Mutable private VoxelShape[] occlusionShapes;
    @Shadow @Final @Mutable private boolean[] faceSturdy;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void organellium$internarPiezas(BlockState estado, CallbackInfo ci) {
        this.collisionShape = InternerFormas.de(this.collisionShape);
        if (this.occlusionShapes != null) {
            this.occlusionShapes = InternerFormas.de(this.occlusionShapes);
        }
        this.faceSturdy = InternerFormas.de(this.faceSturdy);
    }
}
