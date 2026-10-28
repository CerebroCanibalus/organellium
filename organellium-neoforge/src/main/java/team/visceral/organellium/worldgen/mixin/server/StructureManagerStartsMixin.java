// [DELTA] (2026-10-28) - Module: neoforge
//
// EL SEXTO CONSUMIDOR DEL ANILLO: `StructureManager.fillStartsForStructure`, que llama
// `ChunkGenerator.applyBiomeDecoration` (o sea el paso FEATURES).
//
// QUE HACE VANILLA (verificado en el extracto, StructureManager:71-83):
//
//     public void fillStartsForStructure(Structure s, LongSet refs, Consumer<StructureStart> out) {
//         for (long i : refs) {
//             SectionPos sp = SectionPos.of(new ChunkPos(i), level.getMinSection());
//             StructureStart st = this.getStartForStructure(sp, s,
//                 this.level.getChunk(sp.x(), sp.z(), ChunkStatus.STRUCTURE_STARTS));  // <-- SS del vecino
//             if (st != null && st.isValid()) out.accept(st);
//         }
//     }
//
// Por cada REFERENCIA del chunk, pide el chunk referenciado **en estado STRUCTURE_STARTS**, en medio de
// FEATURES. Con el candado puesto existen; sin el, no, y lanza (CrashReport + WMI, ~3 s cada uno).
// Y ojo: no basta con bajar el requisito a EMPTY, porque aqui se pide SS **explicitamente** y
// `WorldGenRegion` comprueba `p_331853_.isOrBefore(chunkstatus)`: SS no es "or before" EMPTY.
//
// LA RESPUESTA ES LA MISMA QUE EN SR: los starts ya los tenemos en el indice. Se resuelven ahi y se
// escribe la lista. Si a alguna referencia le falta el indice, NO se cancela y decide vanilla: nunca
// se inventa un start (`startsDeRefs` devuelve null en ese caso).
//
// SOLO EN WORLDGEN: si el nivel no es una `WorldGenRegion`, se delega. `startsForStructure` tambien se
// usa fuera de la generacion (gameplay, /locate) y ahi el indice no pinta nada.
//
// Kill switch: -Dorganellium.piramide.features.starts=true (default OFF: vanilla exacto). (^o^)
package team.visceral.organellium.worldgen.mixin.server;

import java.util.List;
import java.util.function.Consumer;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.LevelAccessor;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import team.visceral.organellium.worldgen.estructuras.EstructurasRefs;

@Mixin(StructureManager.class)
public abstract class StructureManagerStartsMixin {

    /** El campo es `LevelAccessor level` (NO `WorldGenLevel`): verificado en el extracto. (o_-) */
    @Shadow
    @Final
    private LevelAccessor level;

    @Inject(method = "fillStartsForStructure", at = @At("HEAD"), cancellable = true)
    private void organellium$startsDesdeIndice(Structure estructura, LongSet refs,
                                               Consumer<StructureStart> salida, CallbackInfo ci) {
        if (!Boolean.getBoolean("organellium.piramide.features.starts")) {
            return;
        }
        if (!(this.level instanceof WorldGenRegion region)) {
            return; // fuera de worldgen: que decida vanilla
        }
        List<StructureStart> resueltos = EstructurasRefs.startsDeRefs(
                ((WorldGenRegionAccess) region).getServerLevel(), estructura, refs);
        if (resueltos == null) {
            return; // al indice le falta algo: vanilla, sin inventar
        }
        for (StructureStart s : resueltos) {
            salida.accept(s);
        }
        ci.cancel();
    }
}