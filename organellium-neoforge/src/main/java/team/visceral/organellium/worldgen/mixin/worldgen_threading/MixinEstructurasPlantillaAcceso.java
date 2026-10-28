// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: worldgen/mixin/worldgen_threading
//
// Accessor de `StructureTemplate.palettes` (privado, sin getter). Contrato puro: un
// getter. Va en `worldgen_threading` para caer en una regla de paquete EXISTENTE.
// NO toca `MixinStructureTemplate` (el del fix de C2ME): son clases distintas y este
// solo LEE. (^o^)
package team.visceral.organellium.worldgen.mixin.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.worldgen.estructuras.IEstructurasPlantilla;

import java.util.List;

@Mixin(StructureTemplate.class)
public abstract class MixinEstructurasPlantillaAcceso implements IEstructurasPlantilla {

    @Shadow
    @Final
    private List<StructureTemplate.Palette> palettes;

    @Override
    public List<StructureTemplate.Palette> organellium$paletas() {
        return this.palettes;
    }
}