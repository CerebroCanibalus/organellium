// [DELTA] LUMINA (2026-11-30): EL GATE DEL FANTASMA Y DEL TOPE DE LA CACHE.
//
// QUE VIGILA (dos defectos medidos en la partida del General del 30-11):
//
//   (1) LA CERTIFICACION. `VoxelOccupancyBuffer.refreshSection` marcaba `BIT_OCUPACION` SIEMPRE,
//       tambien cuando el chunk no estaba cargado (la rejilla se rellena A CERO en ese caso). La GPU
//       recibia "fiate de esta rejilla" con una rejilla vacia dentro y el horneado la lee como AIRE
//       => la luz de un emisor bajo tierra atraviesa la piedra y sale a la superficie. Y el mismo
//       slot estaba en DOS verdades: `ValidezSlots.recalcular` lo apagaba (`tieneOcupacion` exige
//       `slotConDato`) y `refreshSection` lo encendia acto seguido. La verdad unica es `hayDato`.
//
//   (2) EL TOPE DE LA CACHE. `VoxelOccupancy.BUDGET` estaba cableado en 2048 con un anillo de 8000
//       posiciones: cada pasada del barrido pide 8000 y la cache no puede tenerlas, asi que el
//       barrido paga ~6000 lecturas del MUNDO por pasada y la caja no queda al dia nunca. Es la
//       misma enfermedad que la landmine 210 (un tope a mano que envejece con la caja).
//
// POR QUE ES UN GATE Y NO UNA CURIOSIDAD: los dos defectos son INVISIBLES en el build (compilan,
// corren y mienten), y los dos se arreglan con una linea que cualquiera puede "simplificar" de
// vuelta. La tabla de abajo fija la FORMA de las dos reglas. (x_x)
//
// ASCII puro.

package team.visceral.organellium.render.lighting;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CertificadoOcupacionTest {

    private static final Path BUFFER = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/VoxelOccupancyBuffer.java");

    /**
     * La regla, combo a combo: sin dato NO se certifica. Si alguien la devuelve a {@code true},
     * los fantasmas de superficie vuelven y ningun otro test se entera. (o_-)
     */
    @Test
    void laRejillaDeCortesiaNoSeCertifica() {
        assertTrue(EstadoSeccion.certificaOcupacion(true), "con dato del mundo SI se certifica");
        assertFalse(EstadoSeccion.certificaOcupacion(false),
                "sin chunk la rejilla es de cortesia (ceros): NO se certifica (landmine 209)");
    }

    /**
     * [DELTA] (2026-11-30) LA SEGUNDA MITAD: un tile horneado a ciegas tiene que tirarse cuando el
     * dato llega, aunque el contenido sea el mismo. MEDIDO en `fantasma1`: `nivel=7` sobre una losa
     * sellada porque "ceros de cortesia -> ceros de aire" no era un cambio. (x_x)
     */
    @Test
    void elDatoQueLlegaTardeInvalidaElTile() {
        assertTrue(VoxelOccupancyBuffer.invalidaTile(true, false, false), "cambio de contenido: si");
        assertTrue(VoxelOccupancyBuffer.invalidaTile(false, true, false),
                "llegar el dato donde no lo habia: si (es el fantasma)");
        assertFalse(VoxelOccupancyBuffer.invalidaTile(false, false, false),
                "seguir sin dato: no hay nada que rehacer");
        assertFalse(VoxelOccupancyBuffer.invalidaTile(false, true, true),
                "dato que ya estaba: no se rehace (seria un bucle)");
    }

    /**
     * El tope de la cache tiene que caber la CAJA ENTERA. Si se queda corto, el barrido no puede
     * dejar la caja al dia y se paga una pasada de lecturas del mundo por cada vuelta. (x_x)
     */
    @Test
    void elTopeDeLaCacheCabeLaCajaEntera() {
        int tope = VoxelOccupancy.budgetEfectivo();
        int slots = VoxelOccupancyBuffer.SLOTS;
        assertTrue(tope >= slots,
                "el tope de la cache (" + tope + ") tiene que cubrir el anillo (" + slots
                        + "): con menos, cada pasada del barrido relee el mundo (landmine 210)");
    }

    /**
     * La FORMA del codigo: toda marca de `BIT_OCUPACION` en `refreshSection` pasa por la puerta.
     * Sin esto, volver a la marca incondicional compila, pasa los otros tests y reintroduce el
     * fantasma. Se mira el fuente SIN comentarios, que es lo que se compila. (o_O)
     */
    @Test
    void refreshSectionNoCertificaFueraDeLaPuerta() throws IOException {
        String fuente = Files.readString(BUFFER, StandardCharsets.UTF_8)
                .replaceAll("(?m)//.*$", "");

        int marcas = 0;
        int i = fuente.indexOf("ValidezSlots.marcar(rslotRefresh, ValidezSlots.BIT_OCUPACION)");
        while (i >= 0) {
            marcas++;
            String antes = fuente.substring(Math.max(0, i - 240), i);
            assertTrue(antes.contains("certificaOcupacion(hayDato)"),
                    "cada `marcar(BIT_OCUPACION)` de refreshSection va dentro de "
                            + "`if (EstadoSeccion.certificaOcupacion(hayDato))`");
            i = fuente.indexOf("ValidezSlots.marcar(rslotRefresh, ValidezSlots.BIT_OCUPACION)", i + 1);
        }
        assertTrue(marcas >= 1, "refreshSection tiene que certificar la ocupacion de algun modo");

        assertTrue(fuente.contains("ValidezSlots.limpiar(rslotRefresh, ValidezSlots.BIT_OCUPACION)"),
                "el camino sin dato tiene que APAGAR el bit (no basta con no encenderlo)");
    }
}
