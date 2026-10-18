// [DELTA] Organellium (2026-10-18) - Module: worldgen/cellbounds
//
// ESTADO COMPARTIDO del salteo de celdas. Existe porque la DECISION se toma en `selectCellYZ`
// (mixin sobre `NoiseChunk`) y se CONSUME en `doFill` (mixin sobre `NoiseBasedChunkGenerator`):
// dos clases distintas, un solo hecho que comunicar.
//
// Van DOS cosas, y las dos son por celda:
//   - `cellMode`: NORMAL / AIR / SOLID. Lo escribe `CellBoundsSkipMixin` en `selectCellYZ`.
//   - `bounds`:   las cotas compiladas del chunk (se compilan una vez, en `initializeForFirstCellX`).
//
// POR QUE `cellMode` Y NO UN BOOLEANO: el `doFill` necesita distinguir los dos casos. AIR => no
// escribir NADA (vanilla lo filtra solo). SOLID => escribir `defaultBlock` directo, sin interpolar,
// que es donde esta el ahorro del loop por bloque (^o^)
package team.visceral.organellium.worldgen.cellbounds;

public interface ICellSortState {

    int NORMAL = 0;
    int AIR = 1;
    int SOLID = 2;

    /** Modo de la celda que `selectCellYZ` acaba de preparar. */
    int organellium$cellMode();

    /** Fijado por `selectCellYZ`. */
    void organellium$setCellMode(int mode);

    /**
     * true si el llamador acepta el modo SOLID. Lo fija `doFill` ANTES de empezar las celdas:
     * `defaultBlock != AIR && !voidTerrain`. El salteo por celda NO puede saberlo por su cuenta
     * (depende del `NoiseGeneratorSettings` del generador, no del `NoiseChunk`).
     */
    boolean organellium$solidAllowed();

    void organellium$setSolidAllowed(boolean allowed);
}
