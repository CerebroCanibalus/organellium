// [DELTA] MEMORIA (2026-12-10) - UNA LECTURA CONGELADA DE UN SUMIDERO.
//
// Es lo que devuelve la instantanea: un valor actual y el pico visto. `actual` negativo significa
// "no disponible" (el sumidero fallo al leerse) y NO se formatea: mejor un hueco declarado que un
// cero que se confunde con "no gasta". (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

/**
 * [DELTA] MEMORIA (2026-12-10) Un sumidero leido en un instante. (o_-)
 *
 * @param id      el identificador estable que devolvio el registro
 * @param nombre  el nombre corto (`lumina.campo`)
 * @param tipo    de que banco sale
 * @param dominio quien lo paga
 * @param actual  bytes ahora (-1 = no disponible)
 * @param pico    el maximo visto desde que se registro
 */
public record Entrada(int id, String nombre, TipoMemoria tipo, Dominio dominio, long actual, long pico) {
}
