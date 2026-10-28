// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: worldgen/mixin/worldgen_threading
//
// Accessor de los campos protegidos de `StructurePlacement` que el registro de
// estructuras necesita para reproducir `isStructureChunk` fuera de vanilla.
//
// CONTRATO PURO: tres getters y nada mas. No hay gate porque no hay comportamiento que
// apagar: si no se enciende ninguna bandera del frente, estos metodos no se llaman
// nunca. Va en `worldgen_threading` para que lo cubra una regla de paquete EXISTENTE
// (sin tocar MixinConfig ni MixinPlugin). (^o^)
package team.visceral.organellium.worldgen.mixin.worldgen_threading;

import net.minecraft.world.level.levelgen.structure.placement.StructurePlacement;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import team.visceral.organellium.worldgen.estructuras.IEstructurasPlacement;

import java.util.Optional;

@Mixin(StructurePlacement.class)
public abstract class MixinEstructurasPlacementAcceso implements IEstructurasPlacement {

    @Shadow
    @Final
    private int salt;

    @Shadow
    @Final
    private float frequency;

    @Shadow
    @Final
    private StructurePlacement.FrequencyReductionMethod frequencyReductionMethod;

    @Shadow
    @Final
    private Optional<StructurePlacement.ExclusionZone> exclusionZone;

    @Override
    public int organellium$salt() {
        return this.salt;
    }

    @Override
    public float organellium$frequency() {
        return this.frequency;
    }

    @Override
    public int organellium$frequencyReductionMethodOrdinal() {
        return this.frequencyReductionMethod.ordinal();
    }

    @Override
    public boolean organellium$tieneZonaDeExclusion() {
        return this.exclusionZone.isPresent();
    }

    @Override
    public Optional<?> organellium$zonaDeExclusion() {
        return this.exclusionZone;
    }
}