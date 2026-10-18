// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// CONTRATO DUCK: exponer las esquinas de un `NoiseChunk.NoiseInterpolator` sin AT ni reflexion.
//
// POR QUE EXISTE: `slice0`/`slice1` son PACKAGE-PRIVATE en `NoiseChunk.NoiseInterpolator` (extract,
// lineas 663/664). `CellBounds` es una clase PURA (no un mixin), asi que no puede `@Shadow`earlas:
// necesita un contrato. El mixin `NoiseInterpolatorCornersMixin` lo implementa con `@Shadow`.
//
// QUE SON: las esquinas de la celda ya evaluadas, `[cellZ + dz][cellY + dy]`, una matriz por slice.
// El nodo `Corners` de `CellBounds` las lee para acotar la celda sin evaluar la DF.
// OJO: nuestro `NoiseChunkVectorFillMixin` (flag `organellium.fill.vector`, DEFAULT ON) ESCRIBE esas
// mismas matrices. Componen (uno escribe, el otro solo lee), pero se verifica con el gate, no se
// asume (^o^)
package team.visceral.organellium.worldgen.cellbounds;

public interface INoiseInterpolator {

    /** Esquinas del slice 0 (`[cellZ + dz][cellY + dy]`). */
    double[][] organellium$slice0();

    /** Esquinas del slice 1. */
    double[][] organellium$slice1();
}
