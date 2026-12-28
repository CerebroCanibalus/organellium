// [DELTA] LIGERO (2026-12-19) - Module: neoforge
//
// ACCESOR de la entrada de la pila de packs: `PackEntry` es package-private, asi que el mixin
// principal (en otro paquete) lee `resources()` a traves de este invoker. (o_-)
package team.visceral.organellium.render.mixin.ligero;

import net.minecraft.server.packs.PackResources;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(targets = "net.minecraft.server.packs.resources.FallbackResourceManager$PackEntry")
public interface FallbackResourceManagerPackEntryLigeroAccessor {

    @Invoker("resources")
    PackResources ligero$recursos();
}
