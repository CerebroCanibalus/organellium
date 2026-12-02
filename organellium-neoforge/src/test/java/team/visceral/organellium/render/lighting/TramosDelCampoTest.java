// [DELTA] LUMINA PERF (2026-12-02) - Module: neoforge
//
// LA PUERTA DE LOS TRAMOS DE TARJETA: CUANTOS SON Y EN QUE ORDEN.
//
// POR QUE EXISTE (el crash que la crea): al partir `fuentes` en `lejos` / `subidas` / `sombra` se
// anadieron dos marcas al `FrameTimer`, pero el acumulador se quedo con cinco huecos
// (`new double[5]`). El primer frame en juego murio con
//     java.lang.ArrayIndexOutOfBoundsException: Index 5 out of bounds for length 5
//         at net.vulkanmod.vulkan.FrameTimer.tramo(FrameTimer.java:409)
// Un numero que tiene que decir lo mismo en tres arrays y en el bucle del informe no puede estar
// escrito tres veces. Ahora lo dice `FrameTimer.TRAMOS` y esta puerta comprueba que CUADRA con las
// marcas: si alguien anade un tramo a `desde` y no lo mete aqui, el rojo sale en el build, no en una
// partida.
//
// ASCII puro. (^_^)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.vulkanmod.vulkan.FrameTimer;
import org.junit.jupiter.api.Test;

class TramosDelCampoTest {

    private static final Path TIMER = Path.of(
            "src/main/java/net/vulkanmod/vulkan/FrameTimer.java");

    /**
     * **LA LISTA DE MARCAS ES CONSECUTIVA Y ACABA EN LA ULTIMA.** Los tramos son diferencias entre
     * marcas seguidas (`t[desde[i]] - t[desde[i] - 1]`), asi que un hueco en la lista publicaria el
     * trabajo de otro pase como si fuera el suyo. (o_-)
     */
    @Test
    void laListaDeMarcasEsConsecutiva() throws Exception {
        List<String> desde = desdeDe(leer(TIMER));

        assertEquals(FrameTimer.TRAMOS, desde.size(),
                "`desde` tiene " + desde.size() + " marcas y `TRAMOS` dice " + FrameTimer.TRAMOS
                        + ": un tramo esta declarado en un sitio y no en el otro");
        // Las marcas tienen que ser CONSECUTIVAS y en este orden: cada tramo es la diferencia con la
        // anterior (`t[desde[i]] - t[desde[i] - 1]`), asi que un hueco o un cambio de orden publica el
        // trabajo de un pase como si fuera el de otro. Los numeros salen de las constantes.
        String[] esperado = {"M_HORNEADO", "M_LEJOS", "M_SUBIDAS", "M_SOMBRA", "M_SPLAT", "M_BLUR",
            "M_FIN_CAMPO"};
        assertEquals(List.of(esperado), desde,
                "la lista de marcas tiene que ser horneado, lejos, subidas, sombra, splat, blur, fin");
        assertEquals(FrameTimer.M_HORNEADO, FrameTimer.M_ENTRADA + 1, "el primer tramo empieza tras la entrada");
        assertEquals(FrameTimer.M_LEJOS, FrameTimer.M_HORNEADO + 1, "marcas consecutivas: lejos");
        assertEquals(FrameTimer.M_SUBIDAS, FrameTimer.M_LEJOS + 1, "marcas consecutivas: subidas");
        assertEquals(FrameTimer.M_SOMBRA, FrameTimer.M_SUBIDAS + 1, "marcas consecutivas: sombra");
        assertEquals(FrameTimer.M_SPLAT, FrameTimer.M_SOMBRA + 1, "marcas consecutivas: splat");
        assertEquals(FrameTimer.M_BLUR, FrameTimer.M_SPLAT + 1, "marcas consecutivas: blur");
        assertEquals(FrameTimer.M_FIN_CAMPO, FrameTimer.M_BLUR + 1, "marcas consecutivas: fin del campo");
        assertTrue(FrameTimer.M_FIN_CAMPO < FrameTimer.MARCAS,
                "la ultima marca tiene que caber en el pool (`MARCAS`)");
    }

    /**
     * **LOS ACUMULADORES Y EL BUCLE DEL INFORME USAN `TRAMOS`, NO UN NUMERO.** Es exactamente el
     * literal que se quedo atras y tumbo el cliente: un `new double[5]` con siete tramos publicados.
     */
    @Test
    void losAcumuladoresSalenDeLaConstante() throws Exception {
        String src = sinComentarios(leer(TIMER));
        assertTrue(src.contains("new double[TRAMOS]"),
                "el acumulador tiene que dimensionarse con `TRAMOS`, no con un literal");
        assertTrue(src.contains("new int[TRAMOS]"),
                "el contador por tramo tambien");
        assertTrue(src.contains("for (int i = 0; i < TRAMOS; i++)"),
                "el bucle que rellena los tramos usa la constante");

        // Y el informe imprime UN valor por tramo: `tramo(0)` .. `tramo(TRAMOS-1)`.
        Matcher m = Pattern.compile("tramo\\((\\d+)\\)").matcher(src);
        int max = -1;
        int n = 0;
        while (m.find()) {
            max = Math.max(max, Integer.parseInt(m.group(1)));
            n++;
        }
        assertEquals(FrameTimer.TRAMOS, max + 1,
                "el informe imprime tramos hasta " + max + ": si sobra o falta uno, se publica `n/a`");
        assertTrue(n >= FrameTimer.TRAMOS, "el informe tiene que imprimir los " + FrameTimer.TRAMOS + " tramos");
    }

    /** Los NOMBRES de `int[] desde = { ... }` (el unico array del fuente con ese nombre). */
    private static List<String> desdeDe(String src) {
        int ini = src.indexOf("int[] desde = {");
        assertTrue(ini >= 0, "no encuentro `int[] desde = {` en FrameTimer");
        int fin = src.indexOf('}', ini);
        assertTrue(fin > ini, "no encuentro el cierre de `desde`");
        List<String> out = new ArrayList<>();
        String cuerpo = src.substring(ini, fin).replace("int[] desde = {", "");
        for (String trozo : cuerpo.split(",")) {
            String t = trozo.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return out;
    }

    private static String sinComentarios(String src) {
        StringBuilder sb = new StringBuilder();
        for (String linea : src.split("\n")) {
            int c = linea.indexOf("//");
            sb.append(c >= 0 ? linea.substring(0, c) : linea).append('\n');
        }
        return sb.toString();
    }

    private static String leer(Path f) throws Exception {
        return new String(Files.readAllBytes(f), StandardCharsets.UTF_8).replace("\r", "");
    }
}
