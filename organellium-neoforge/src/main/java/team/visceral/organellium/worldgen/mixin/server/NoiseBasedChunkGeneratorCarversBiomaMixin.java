// [DELTA] (2026-10-28) - Module: neoforge
//
// EL TERCER CONSUMIDOR DEL ANILLO: el bucle +-8 de `applyCarvers`. Y este se arregla SIN perder nada.
//
// QUE HACE VANILLA (`NoiseBasedChunkGenerator.applyCarvers`, verificado en el extracto):
//
//     for (int j = -8; j <= 8; j++)
//       for (int k = -8; k <= 8; k++) {
//         ChunkPos vecino = new ChunkPos(chunkpos.x + j, chunkpos.z + k);
//         ChunkAccess chunkaccess = region.getChunk(vecino.x, vecino.z);          // <-- 289 chunks
//         BiomeGenerationSettings bgs = chunkaccess.carverBiome(
//             () -> getBiomeGenerationSettings(biomeSource.getNoiseBiome(
//                 QuartPos.fromBlock(vecino.getMinBlockX()), 0,
//                 QuartPos.fromBlock(vecino.getMinBlockZ()), sampler())));
//
// El chunk del vecino se usa para UNA sola cosa: el MEMO de `ChunkAccess.carverBiome`. Y el valor
// memoizado es **funcion pura de la posicion del vecino** (su `getMinBlockX/Z` y el sampler). O sea:
// el chunk no aporta ni un dato.
//
// CONSECUENCIA: aqui NO hay que degradar nada. Si el vecino no esta, se evalua el supplier directo y
// el resultado es **identico** al de vanilla. Lo unico que se pierde es un memo que, para un chunk
// que no existe, nunca se habia llenado.
//
// (Y explica por que el analisis de carvers decia "+-12 es contabilidad, no datos": era literal.)
//
// Kill switch: -Dorganellium.piramide.carvers.bioma=true (default OFF: vanilla exacto). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.function.Supplier;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.chunk.ChunkAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

@Mixin(net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator.class)
public abstract class NoiseBasedChunkGeneratorCarversBiomaMixin {

    @Unique
    private static boolean organellium$activo() {
        return Boolean.getBoolean("organellium.piramide.carvers.bioma");
    }

    /** Si el vecino no esta, `null`: no se inventa un chunk, se marca su ausencia. (o_-) */
    @WrapOperation(
            method = "applyCarvers",
            at = @At(value = "INVOKE",
                    // OJO: el receptor es `WorldGenRegion` (el PRIMER parametro de applyCarvers), no
                    // `WorldGenLevel`. Con el owner equivocado el inyector no encuentra la llamada y
                    // `defaultRequire=1` tumba el TRANSFORM de la clase entera: el sintoma es que el
                    // mundo no arranca y no se genera NADA. Medido en G7. (x_x)
                    target = "Lnet/minecraft/server/level/WorldGenRegion;getChunk(II)"
                            + "Lnet/minecraft/world/level/chunk/ChunkAccess;"))
    private static ChunkAccess organellium$vecinoOpcional(net.minecraft.server.level.WorldGenRegion nivel,
                                                          int x, int z,
                                                          Operation<ChunkAccess> original) {
        if (!organellium$activo()) {
            return original.call(nivel, x, z);
        }
        try {
            return original.call(nivel, x, z);
        } catch (Throwable ex) {
            if (organellium$vecinoAusente(ex)) {
                return null;
            }
            throw ex;
        }
    }

    /**
     * El memo que el chunk aportaba. Con el chunk presente se delega (memo intacto, coste igual que
     * vanilla); sin el, se evalua el supplier: **mismo valor**, sin memo. (mu_mu)
     */
    @Redirect(
            method = "applyCarvers",
            at = @At(value = "INVOKE",
                    target = "Lnet/minecraft/world/level/chunk/ChunkAccess;carverBiome("
                            + "Ljava/util/function/Supplier;)Lnet/minecraft/world/level/biome/BiomeGenerationSettings;"))
    private static BiomeGenerationSettings organellium$carverBiomeSinChunk(
            ChunkAccess chunk, Supplier<BiomeGenerationSettings> supplier) {
        if (chunk == null) {
            return supplier.get();
        }
        return chunk.carverBiome(supplier);
    }

    @Unique
    private static boolean organellium$vecinoAusente(Throwable ex) {
        for (Throwable t = ex; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && m.contains("unavailable during world generation")) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}