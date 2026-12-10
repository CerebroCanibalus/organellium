// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// EL CONTRATO DEL MAPA DE LUZ COMPARTIDO. `DataLayerStorageMap` (y su mapa de cielo/bloque) guarda
// sus capas en `MapaGuia` en vez del Long2ObjectOpenHashMap de vanilla; la "foto" que lee el hilo de
// render ya no es una copia: es el MISMO mapa concurrente, y `copy()` solo clona lo pequeno
// (topSections / lowestY).
//
// POR QUE VIVE FUERA DEL PAQUETE DE MIXINS: Mixin PROHIBE que una clase no-mixin del paquete de
// mixins sea referenciada por el target ("is in a defined mixin package and cannot be referenced
// directly", medido 10-12 al arrancar). Esta interfaz la nombra `DataLayerStorageMap`, asi que tiene
// que estar fuera del arbol que escanea el plugin. (x_x)
//
// ASCII puro. (o_-)
package team.visceral.organellium.worldgen.light;

import net.minecraft.world.level.chunk.DataLayer;

import team.visceral.organellium.memoria.MapaGuia;

/**
 * [DELTA] MEMORIA (2026-12-10) Acceso al mapa concurrente del storage de luz. (o_-)
 */
public interface MapaDeLuzAcceso {

    /** El mapa concurrente de capas (compartido entre el que escribe y el que lee). (o_-) */
    MapaGuia<DataLayer> organelliumMapa();

    /** Lo fija en una copia para que las dos compartan el MISMO mapa. (o_-) */
    void organelliumMapa(MapaGuia<DataLayer> mapa);
}
