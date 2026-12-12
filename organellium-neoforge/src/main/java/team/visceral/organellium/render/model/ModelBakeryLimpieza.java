// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA BOCA PARA SOLTAR LOS INTERMEDIOS DEL HORNEADO (implementada por `ModelBakeryMixin`).
//
// Por que una interfaz: el campo que hay que vaciar es privado del `ModelBakery` y el que decide
// CUANDO (despues del evento de NeoForge, para no romper a los mods que miran el bakery durante el
// horneado) es `ModelManager`. La interfaz es el contrato entre los dos mixins sin abrir campos.
// (o_-)
package team.visceral.organellium.render.model;

public interface ModelBakeryLimpieza {
    /** Suelta los mapas intermedios del horneado que ya no se vuelven a leer. (o_-) */
    void organellium$limpiarCaches();
}
