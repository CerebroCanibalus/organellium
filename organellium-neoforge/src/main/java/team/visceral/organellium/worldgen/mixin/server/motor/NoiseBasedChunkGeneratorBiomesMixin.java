// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server.motor;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.BiomeResolver;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuBiomasMotor;

/**
 * [DELTA] (2026-10-26) ADR-0018 S2-M3: BIOMES del motor GPU. Cancela
 * {@code NoiseBasedChunkGenerator.doCreateBiomes} CUANDO el device sirvio la rejilla de hojas;
 * cualquier otro caso deja correr vanilla intacta (los por-que estan en el motor).
 *
 * <p>Aplicacion: auto-descubrimiento por el MixinPlugin (arbol {@code worldgen/mixin/**}), como
 * los mixins de fastnoise. El gate de ENCENDIDO es en runtime ({@code organellium.coral.biomas},
 * lectura vigente por llamada - landmine de init de clase), no por flag de arranque: el mixin
 * siempre se aplica pero solo actua con el organo activo.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorBiomesMixin {

    @Shadow @Final protected BiomeSource biomeSource;

    @Inject(method = "doCreateBiomes", at = @At("HEAD"), cancellable = true)
    private void organellium$biomasDelMotor(Blender blender, RandomState randomState,
                                            StructureManager structureManager, ChunkAccess chunk,
                                            CallbackInfo ci) {
        if (OrganelliumGpuBiomasMotor.servir(this.biomeSource, chunk, randomState, blender)) {
            ci.cancel();
        }
    }
}
