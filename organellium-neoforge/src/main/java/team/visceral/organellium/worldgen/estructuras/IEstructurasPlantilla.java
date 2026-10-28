// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// Contrato de acceso a la lista de paletas de `StructureTemplate` (campo privado, sin
// getter publico en 1.21.1). Necesario para E1: sin paletas no hay estados que subir.
// Contrato puro, mismo patron que `ICacheOnce`. (^o^)
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;

import java.util.List;

public interface IEstructurasPlantilla {

    List<StructureTemplate.Palette> organellium$paletas();

    static IEstructurasPlantilla de(Object plantilla) {
        return (IEstructurasPlantilla) plantilla;
    }
}