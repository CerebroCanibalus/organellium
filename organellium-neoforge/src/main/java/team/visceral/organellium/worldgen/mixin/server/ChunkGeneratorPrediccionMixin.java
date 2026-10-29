// [DELTA] (2026-10-28) - Module: neoforge
//
// LA VENTANA: prediccion de arboles al EMPEZAR la decoracion.
//
// Se engancha `applyBiomeDecoration` (no `generateFeatures`) porque es el primer sitio donde el
// heightmap ya esta imprimado (lo hace `generateFeatures` justo antes) y todavia no ha corrido ninguna
// feature. Predecir antes daria posiciones sobre un mundo que aun no ha sido "peinado".
//
// Aqui NO se aplica nada: solo se piden las posiciones y se encola el lote en el hilo de copia. La
// aplicacion sigue siendo al RETURN de `generateFeatures`, con la region viva (ver
// `ChunkStatusTasksFeaturesMixin`). Entre los dos hay ~8,6 ms de fase para una espera de 4,13 ms.
//
// PROBADO QUE SE APLICA (landmine 30): un mixin fuera de su config no se aplica y NO avisa, asi que
// esta registrado en `organellium-worldgen.mixins.json` y la canaria `[Pregen] ARBOLESGPU` publica
// `predichos=` — si esa cifra no sube, el enganche no esta puesto aunque el codigo se vea bien. (o_-)
package team.visceral.organellium.worldgen.mixin.server;

import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.features.ArbolesConector;

@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorPrediccionMixin {

    @Inject(method = "applyBiomeDecoration(Lnet/minecraft/world/level/WorldGenLevel;"
            + "Lnet/minecraft/world/level/chunk/ChunkAccess;"
            + "Lnet/minecraft/world/level/StructureManager;)V",
            at = @At("HEAD"))
    private void organellium$predecirArboles(WorldGenLevel nivel, ChunkAccess chunk,
                                             StructureManager estructuras, CallbackInfo ci) {
        ArbolesConector.predecir(nivel, (ChunkGenerator) (Object) this, chunk);
    }
}
