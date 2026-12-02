// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DE LA COLA DE SUCIOS: UNA PASADA, NO UNA POR SECCION.
//
// POR QUE EXISTE: mover la caja llamaba a `removeQueueSlot(slot)` por CADA seccion que entraba y
// cada llamada barria la cola entera con dos divisiones por entrada. Con 400 entrando y 8.000 en
// cola son 3,2 millones de vueltas, y se pagaba ENTERO en el frame del movimiento.
//
// MEDIDO (`lago-sucio`, 12:48:56): `sucioMueve = 166,78 ms` en ese frame, y `sucioEspera` no llego
// ni a 0,05 ms => no era el candado del hilo del servidor, era el bucle. Ese es el tiron que el
// General reporta como "lag al moverme entre chunks".
//
// Este gate vigila la FORMA (que el arreglo no se deshaga sola en un merge futuro). La prueba del
// numero es la medida; la del texto es que la estructura siga siendo la buena. ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class ColaDeSuciosTest {

    private static final Path CAMPO = Path.of(
            "src/main/java/team/visceral/organellium/render/lighting/OrganelliumField.java");

    /**
     * **MOVER LA CAJA RECORRE LA COLA UNA VEZ.**
     *
     * <p>Se prohibe el patron viejo por nombre: si alguien vuelve a sacar la cola por seccion, el
     * coste vuelve a ser `entrantes x cola` y el tiron de 166 ms regresa sin que ningun test de
     * imagen lo note (la foto sale igual, solo que a trompicones). (x_x)</p>
     */
    @Test
    void moverLaCajaRecorreLaColaUnaVez() throws Exception {
        String src = leer(CAMPO);
        // Sin comentarios: el arreglo se EXPLICA citando el nombre viejo y un test que lea el texto
        // crudo se pone rojo por la explicacion (landmine 239). Solo cuenta el codigo.
        String mover = sinComentarios(entre(src, "private static int markDirtyOnBoxMove(", "private static boolean[] axisAffected("));

        assertTrue(mover.contains("sacarDeLaCola(ENTRAN_SLOTS)"),
                "la capa que entra tiene que sacar la cola con `sacarDeLaCola(ENTRAN_SLOTS)` (una pasada)");
        assertFalse(mover.contains("removeQueueSlot("),
                "volvio el `removeQueueSlot(slot)` por seccion: es O(entrantes x cola) y se paga en el frame");
        // El barrido de la cola no puede quedar dentro del bucle de secciones: se hace UNA vez.
        int bucle = mover.indexOf("for (int i = 0; i < n; i++) {\n                ENTRAN_SLOTS");
        int barrido = mover.indexOf("sacarDeLaCola(ENTRAN_SLOTS)");
        assertTrue(bucle >= 0 && barrido > bucle,
                "el orden tiene que ser: marcar los slots que entran y DESPUES una sola pasada por la cola");
    }

    /**
     * **LA PASADA ES UNA SOLA Y ACABA EN `queueCount = w`.**
     *
     * <p>Y el borrador crece con la caja (`new boolean[SLOTS]`), no con un 8.000 escrito: con la caja
     * de 24 son 13.824 slots y un array corto seria un indice fuera de rango en el primer movimiento.
     * (o_-)</p>
     */
    @Test
    void laPasadaEsUnaSolaYElBorradorCreceConLaCaja() throws Exception {
        String src = leer(CAMPO);
        String pasada = entre(src, "private static void sacarDeLaCola(", "// ---");

        assertTrue(pasada.contains("for (int i = 0; i < queueCount; i++)"),
                "`sacarDeLaCola` recorre la cola UNA vez (un solo bucle)");
        assertTrue(pasada.contains("queueCount = w;"),
                "la compactacion tiene que dejar el contador nuevo");
        assertTrue(src.contains("new boolean[SLOTS]"),
                "el borrador de 'esta seccion entra' se dimensiona con SLOTS (la caja es elegible)");
    }

    /** El codigo sin los comentarios de linea (para no confundir una cita con codigo). (o_-) */
    private static String sinComentarios(String src) {
        StringBuilder sb = new StringBuilder();
        for (String linea : src.split("\n")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    private static String entre(String src, String desde, String hasta) {        int a = src.indexOf(desde);
        assertTrue(a >= 0, "no encuentro `" + desde + "`");
        int b = src.indexOf(hasta, a + desde.length());
        return b < 0 ? src.substring(a) : src.substring(a, b);
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
