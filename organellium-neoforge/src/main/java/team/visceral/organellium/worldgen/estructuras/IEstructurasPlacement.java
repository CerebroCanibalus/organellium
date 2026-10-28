// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// Contrato de acceso a los campos PROTEGIDOS de `StructurePlacement` que el kernel
// necesita (`salt`, `frequency`, `frequencyReductionMethod`, `exclusionZone`) y que
// vanilla no expone por getter publico de la clase base.
//
// Por que un accessor y no reflexion: la jerarquia de intervencion de la casa es
// AT > Evento > Mixin > Reflexion. El AT vive en un fichero COMPARTIDO
// (`META-INF/accesstransformer.cfg`, territorio del coordinador), asi que se resuelve
// con el patron ya establecido en el repo (`ICacheOnce` / `CacheOnceAccessorMixin`):
// una clase-mixin que implementa ESTA interfaz y se castea a la INTERFAZ, nunca a la
// clase-mixin. Contrato puro: solo agrega getters, no cambia comportamiento. (^o^)
package team.visceral.organellium.worldgen.estructuras;

import java.util.Optional;

public interface IEstructurasPlacement {

    int organellium$salt();

    float organellium$frequency();

    /** 0 = DEFAULT (probabilidad), 1 = LEGACY_TYPE_1, 2 = LEGACY_TYPE_2, 3 = LEGACY_TYPE_3. */
    int organellium$frequencyReductionMethodOrdinal();

    boolean organellium$tieneZonaDeExclusion();

    static IEstructurasPlacement de(Object placement) {
        return (IEstructurasPlacement) placement;
    }

    /** El `Optional` vacio del accessor, para no exponer el tipo en la interfaz. (o_-) */
    Optional<?> organellium$zonaDeExclusion();
}