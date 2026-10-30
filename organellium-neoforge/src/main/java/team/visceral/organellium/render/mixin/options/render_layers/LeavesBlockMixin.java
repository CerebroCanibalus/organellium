// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.render.mixin.options.render_layers;

import team.visceral.organellium.Organellium;
import team.visceral.organellium.render.gui.OrganelliumOptions;
import net.minecraft.client.Minecraft;
import net.minecraft.client.GraphicsStatus;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(LeavesBlock.class)
public class LeavesBlockMixin extends Block {
    public LeavesBlockMixin() {
        super(Properties.ofFullCopy(Blocks.AIR));
        throw new AssertionError("Mixin constructor called!");
    }

    @Override
    public boolean skipRendering(BlockState state, BlockState stateFrom, Direction direction) {
        // [DELTA] (2026-10-29) Fase B: Fast = transparente + culling agresivo; Fancy = conservador
        // + opt-in leavesCulling. Las hojas son siempre transparentes (renderCutout=true). (⌒‿⌒)
        if (!(stateFrom.getBlock() instanceof LeavesBlock)) {
            return super.skipRendering(state, stateFrom, direction);
        }
        boolean fast = Organellium.options().quality.leavesQuality == OrganelliumOptions.GraphicsQuality.FAST
                || (Organellium.options().quality.leavesQuality == OrganelliumOptions.GraphicsQuality.DEFAULT
                        && Minecraft.getInstance().options.graphicsMode().get() == GraphicsStatus.FAST);
        if (fast) {
            // Agresivo: culea todas las caras internas entre hojas.
            return true;
        }
        // Conservador (Fancy/Default-fancy): culea solo si el jugador activa leavesCulling.
        if (Organellium.options().quality.leavesCulling) {
            return true;
        }
        return super.skipRendering(state, stateFrom, direction);
    }
}
