// [DELTA] Organellium (2026-10-26) - Module: neoforge
package team.visceral.organellium.worldgen.mixin.server.motor;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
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
 *
 * <p>⊘ {@code @Shadow} de {@code biomeSource} (27-00, crash de arranque MEDIDO): el campo vive
 * en la SUPERCLASE {@code ChunkGenerator}; el shadow se resuelve contra el target y el refmap
 * anota el owner=target => {@code InvalidMixinException: @Shadow field biomeSource was not
 * located} con config {@code required} => MUERTE TOTAL del juego, con el organo APAGADO
 * incluido (los 6 brazos de {@code biomas_m3_r16} murieron asi, CPU 0 % y sin DONE). La puerta
 * sana: cast estandar de mixin {@code (Target)(Object)this} + accessor publico heredado
 * {@code getBiomeSource()}.
 */
@Mixin(NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorBiomesMixin {

    @Inject(method = "doCreateBiomes", at = @At("HEAD"), cancellable = true)
    private void organellium$biomasDelMotor(Blender blender, RandomState randomState,
                                            StructureManager structureManager, ChunkAccess chunk,
                                            CallbackInfo ci) {
        NoiseBasedChunkGenerator self = (NoiseBasedChunkGenerator) (Object) this;
        BiomeSource src = self.getBiomeSource();
        if (OrganelliumGpuBiomasMotor.servir(src, chunk, randomState, blender)) {
            ci.cancel();
        }
    }
}
