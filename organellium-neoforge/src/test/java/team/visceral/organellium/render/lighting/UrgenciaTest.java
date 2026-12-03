// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// LA PUERTA DEL ORDEN DE HORNEADO.
//
// EL DEFECTO QUE CIERRA (medido en `run-client.log`, sesion de las 13:46): `cambio de bloque en
// (4,-3,-8) horneado en 314 frame(s)` y despues cinco cambios a 0 frames. La seccion cambiada ya
// estaba en la cola (la rafaga del arranque encola las 8.000) y `encolarDirecto` salia por
// `if (DIRTY[slot]) return;`, asi que se quedaba donde estuviera detras de dos minutos de mundo.
// El jugador quita una antorcha y sigue viendo su luz: es el reporte "las estaticas sumamente
// lentas".
//
// LA POLITICA ES UNA FUNCION PURA (`OrganelliumField.elegirBake`): se prueba aqui sin GPU y sin
// cola real. Tres mandos, en este orden: URGENTE > CERCANIA > LIFO. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class UrgenciaTest {

    /** Una cola de tres secciones de MUNDO (0,0,0), (4,0,0) y (8,0,0). (o_-) */
    private static int[] cola() {
        return new int[]{0, 0, 0, 4, 0, 0, 8, 0, 0};
    }

    /** Pone la marca de urgencia en la seccion (sx,0,0). */
    private static void urgente(boolean[] marcas, int sx) {
        marcas[VoxelOccupancyBuffer.ringSlot(sx, 0, 0)] = true;
    }

    /**
     * **LO QUE TOCA EL JUGADOR GANA A LA CERCANIA.** Con la camara en (0,0,0), la seccion (0,0,0) es
     * la mas cercana; si la urgente es la de (8,0,0) (un `setblock` lejano), se hornea ESA. Sin esta
     * regla, el cambio esperaba 314 frames (medido).
     */
    @Test
    void unaSeccionUrgenteGanaALaCercania() {
        boolean[] marcas = new boolean[VoxelOccupancyBuffer.SLOTS];
        urgente(marcas, 8);
        assertEquals(2, OrganelliumField.elegirBake(cola(), 3, marcas, 1, 0, 0, 0, true),
                "la urgente es la ultima del array");
        urgente(marcas, 4);
        // Con la de (4,0,0) como UNICA urgente, la elige aunque la 8 sea "mas reciente" en el array.
        marcas[VoxelOccupancyBuffer.ringSlot(8, 0, 0)] = false;
        assertEquals(1, OrganelliumField.elegirBake(cola(), 3, marcas, 1, 0, 0, 0, true),
                "la urgente de en medio, sola, tambien gana");
    }

    /** Sin urgentes manda la cercania: la (0,0,0) con la camara en el centro. (o_-) */
    @Test
    void sinUrgentesMandaLaCercania() {
        boolean[] marcas = new boolean[VoxelOccupancyBuffer.SLOTS];
        assertEquals(0, OrganelliumField.elegirBake(cola(), 3, marcas, 0, 0, 0, 0, true));
        // Con la camara cerca de la ultima, la elegida es la ultima (NO el LIFO por casualidad).
        assertEquals(2, OrganelliumField.elegirBake(cola(), 3, marcas, 0, 8, 0, 0, true));
    }

    /** Con la cercania apagada (`prioridad=false`) se queda el LIFO de siempre: el fondo. (o_-) */
    @Test
    void sinCercaniaNiUrgenciaEsLifo() {
        boolean[] marcas = new boolean[VoxelOccupancyBuffer.SLOTS];
        assertEquals(2, OrganelliumField.elegirBake(cola(), 3, marcas, 0, 0, 0, 0, false));
    }

    /**
     * **UN CONTADOR DESFASADO NO ROMPE EL HORNEADO.** Si `urgentesPendientes` dice que hay urgentes
     * pero ninguna marca esta puesta (una caja que se movio a medias), se cae al camino normal en vez
     * de devolver un indice fuera de rango.
     */
    @Test
    void unContadorDesfasadoNoRompe() {
        boolean[] marcas = new boolean[VoxelOccupancyBuffer.SLOTS];
        int i = OrganelliumField.elegirBake(cola(), 3, marcas, 5, 0, 0, 0, true);
        assertTrue(i >= 0 && i < 3, "el indice tiene que estar en la cola: " + i);
    }

    /**
     * **LA MARCA SE CONSUME.** Es lo que hace que la ventaja dure UN horneado y no secuestre la cola
     * para siempre: el codigo del pop limpia `URGENTE[slot]` y baja el contador. Se fija en el texto
     * porque el pop vive dentro del bucle sincronizado de `bake` (no es extraible sin GPU).
     */
    @Test
    void laMarcaSeConsumeEnElPop() throws Exception {
        String src = java.nio.file.Files.readString(java.nio.file.Path.of(
                "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java"));
        assertTrue(src.contains("URGENTE[slotPop] = false;"),
                "el pop tiene que apagar la urgencia; si no, una seccion ganaria el turno en cada frame");
        assertTrue(src.contains("urgentesPendientes--;"),
                "y bajar el contador, o el bucle barrera la cola entera en cada horneado");
        assertTrue(src.contains("URGENTE[slot] = true;"),
                "`encolarDirecto` tiene que marcar la urgencia cuando la seccion YA estaba en la cola"
                        + " (es el caso medido de los 314 frames)");
    }
}
