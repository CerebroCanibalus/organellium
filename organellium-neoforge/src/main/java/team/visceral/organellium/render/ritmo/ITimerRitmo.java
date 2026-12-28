// [DELTA] RITMO (2026-12-19) - Module: neoforge
//
// CONTRATO DEL CRONOMETRO DEL CLIENTE PARA RITMO. Lo implementa el mixin de `DeltaTracker.Timer`
// y lo llama el mixin de `Minecraft`: asi el partial tick se recupera despues del tick del
// cliente (la referencia hace lo mismo con su interfaz `IJitterFixTimer`; nombres y forma son
// nuestros). (o_-)
package team.visceral.organellium.render.ritmo;

/**
 * [DELTA] RITMO (2026-12-19) Recuperacion del partial tick tras el tick del cliente. (o_-)
 */
public interface ITimerRitmo {

    /** Adelanta el residuo del partial tick hasta `tiempo` (ms), sin pasar de 1. (o_-) */
    void ritmo$recuperar(long tiempo);
}
