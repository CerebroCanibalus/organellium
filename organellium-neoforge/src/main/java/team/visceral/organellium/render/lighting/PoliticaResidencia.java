// [DELTA] F2 del rediseno del atlas (2026-12-16): LA POLITICA DE RESIDENCIA.
//
// QUE ES: cuando el pool no tiene pagina libre, a QUIEN se le quita el reclamo. Es puro: no toca
// Vulkan, lo usan los JUnit y el render.
//
// LA REGLA SALE DE LO MEDIDO (no de la intuicion): soltar lo que esta fuera de vista NO baja el
// residente si eso vuelve y se re-hornea (corrida `vista1`: privadas 774 -> 806, residente
// 98,13 -> 102,13 MB). Asi que la victima tiene que ser una seccion que NO este pendiente de
// horneado; su vuelta la paga el cache de disco (uploadCached), no un horneado.
//
// ORDEN: primero lo fuera de vista (nunca un pixel depende de ello), y de ahi el MAS LEJANO.
// Si todo esta en vista no hay victima: es preferible crecer a quitar luz que se ve. (o_-)
package team.visceral.organellium.render.lighting;

/** Reglas puras de que tile conserva su pagina y cual se desaloja. */
public final class PoliticaResidencia {

    private PoliticaResidencia() {
    }

    /**
     * Elige la victima de un desalojo: el slot RECLAMADO, FUERA DE VISTA, NO PENDIENTE y MAS
     * LEJANO ({@code distancia} mayor). Un slot pendiente se excluye porque re-hornearlo devuelve
     * la pagina y el pico no baja.
     *
     * @return el slot a soltar, o {@code -1} si no hay candidato (todo lo reclamado se ve o esta
     *         pendiente: no se desaloja nada)
     */
    public static int victima(boolean[] reclamado, boolean[] pendiente, boolean[] enVista,
                              int[] distancia, int slots) {
        int mejor = -1;
        int mejorDist = -1;
        for (int s = 0; s < slots; s++) {
            if (!reclamado[s] || pendiente[s] || enVista[s]) {
                continue;
            }
            if (distancia[s] > mejorDist) {
                mejorDist = distancia[s];
                mejor = s;
            }
        }
        return mejor;
    }

    /**
     * Cuantos slots CABEN de verdad en {@code paginas} paginas: cada pagina sirve a
     * {@code slotsPorPagina} slots (8 medidos) y cada slot ocupa 2 paginas de ancho, asi que el
     * numero util es {@code paginas / 2 * slotsPorPagina}. Sirve para decidir si vale la pena
     * desalojar antes de intentarlo. (o_-)
     */
    public static int capacidadEnSlots(int paginas, int slotsPorPagina) {
        return paginas / 2 * slotsPorPagina;
    }
}
