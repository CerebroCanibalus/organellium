// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// CONTRATO DUCK sobre `NoiseChunk$CacheOnce` (clase PACKAGE-PRIVATE => duck como test de tipo).
//
// `function` es el arbol envuelto por el cache. OJO: `CacheOnce` keyea por
// `interpolationCounter`/`arrayInterpolationCounter` (extract, NoiseChunk.java:562-586), asi que
// SALTEAR una celda exige avanzar esos contadores igual que vanilla: si no, el cache devuelve el
// valor de OTRA celda y la corrupcion es silenciosa. Es el landmine #1 del plan.
package team.visceral.organellium.worldgen.cellbounds;

import net.minecraft.world.level.levelgen.DensityFunction;

public interface ICacheOnce {

    /** El arbol envuelto por este cache. */
    DensityFunction organellium$function();
}
