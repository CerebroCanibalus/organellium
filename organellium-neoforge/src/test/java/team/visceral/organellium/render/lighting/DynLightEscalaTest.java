// [DELTA] LUMINA 2.0 (2026-11-18) - puerta de L2-P10: MUCHAS LUCES DINAMICAS (G11).
//
// El motor tenia UN tope de 8 fuentes dinamicas y era el mismo numero en los DOS consumidores, que
// tienen costes incomparables:
//   - el SPLAT del campo: un compute, 1 muestra por bloque, y es lo que ilumina el TERRENO
//     (todos los pixeles de la escena);
//   - el UBO del fragment (`u_DynLightArray[8]`): un bucle POR PIXEL con un DDA por fuente, y solo lo
//     usan las ENTIDADES y las particulas.
//
// P10 los SEPARA: el terreno ve hasta 64; las entidades siguen viendo las 8 de mas score. Esta puerta
// fija esa separacion, porque es la unica forma de que subir el numero no sea 8x el coste de cada
// entidad en pantalla (y de que un cambio en un lado no rompa el otro en silencio).
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

class DynLightEscalaTest {

    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");

    /**
     * **EL PRESUPUESTO DEL SPLAT Y EL DEL POOL DE CANDIDATOS.**
     *
     * <p>El pool de candidatos es el paso PREVIO al top-K: si guarda menos que las ranuras que se van
     * a llenar, pedir 64 fuentes no sirve de nada porque 32 ya se tiraron antes de puntuar. Y el splat
     * no puede pasar de 64 (es el numero que se dimensiona en el SSBO y el que se midio). (o_-)</p>
     */
    @Test
    void elPresupuestoDelSplatYElDelPoolSonCoherentes() {
        assertTrue(DynLightSplatSources.MAX >= 64,
                "el terreno tiene que poder ver 64 fuentes (era 8): " + DynLightSplatSources.MAX);
        assertTrue(DynLightCandidates.MAX_CANDIDATES >= DynLightSplatSources.MAX,
                "el pool de candidatos (" + DynLightCandidates.MAX_CANDIDATES + ") no puede ser MENOR"
                        + " que las ranuras del splat (" + DynLightSplatSources.MAX + "): se tirarian"
                        + " candidatos antes de puntuarlos");
        assertEquals(DynLightSplatSources.MAX * DynLightSplatSources.UINTS_PER_SOURCE * Integer.BYTES,
                DynLightSplatSources.BYTES,
                "el SSBO son 8 uints por fuente (el contrato del shader)");
    }

    /**
     * **EL UBO DEL FRAGMENT NO SE MUEVE: 8.** Es la mitad barata de la decision y la que evita tocar el
     * layout std140 de 16 shaders y el bucle por pixel de cada entidad.
     */
    @Test
    void elUboDelFragmentSigueEnOcho() {
        assertEquals(8, team.visceral.organellium.render.chunk.DynLightState.MAX_SOURCES,
                "el array del fragment (`u_DynLightArray[8]`) y su espejo Java son el MISMO numero:"
                        + " subirlo es un cambio de layout de 16 shaders, no una constante");
    }

    /**
     * **EL SPLAT RECORRE `count` FUENTES, NO UN 8 CABLEADO.** Es el unico sitio del shader donde el
     * numero nuevo tiene efecto: si el bucle estuviera topado a 8, el resto del cambio seria decorativo
     * (landmine 102: un camino escrito y no usado no existe).
     */
    @Test
    void elSplatRecorreLaListaQueLeLlega() throws Exception {
        String s = Files.readString(SPLAT);
        assertTrue(s.contains("for (int e = 0; e < count; e++) {"),
                "el bucle de fuentes va de 0 a `count` (el push constant), no a un literal");
        assertTrue(s.contains("int base = e * 8;"),
                "y el stride sigue siendo 8 uints por fuente (contrato con DynLightSplatSources)");
    }
}
