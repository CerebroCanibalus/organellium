// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// CONTRATO DUCK sobre `NoiseChunk$CacheAllInCell`. Es duck Y test de tipo a la vez: la clase es
// PACKAGE-PRIVATE, asi que desde nuestro paquete no se puede ni nombrar ni hacerle `instanceof`
// directo. `CellBounds.node()` hace `instanceof ICacheAllInCell` y con eso alcanza (^o^)
//
// `noiseFiller` es el arbol que este cache evalua punto por punto por celda. Es EL costo de
// `selectCellYZ` (22,0% del fill medido): compilar sus cotas es lo que permite saltear la celda.
package team.visceral.organellium.worldgen.cellbounds;

import net.minecraft.world.level.levelgen.DensityFunction;

public interface ICacheAllInCell {

    /** El arbol envuelto por este cache (el que `selectCellYZ` llena por celda). */
    DensityFunction organellium$noiseFiller();
}
