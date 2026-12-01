// [DELTA] LUMINA 2.0 (2026-11-19, T12) LA PUERTA DEL TOPE DE `/fill` EN LAS ESCENAS DEL BANCO.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **NINGUNA ESCENA DEL BANCO PUEDE PEDIR UN `/fill` DE MAS DE 32.768 BLOQUES.**
 *
 * <p>MEDIDO el 19-11: la escena `borde` limpiaba el aire con `fill -40 195 -12 40 216 140`, que son
 * **272.646 bloques**. `/fill` topa en 32.768, asi que el comando se rechaza y el servidor lo calla (la
 * escena pone `sendCommandFeedback false`): la escena se construye ENCIMA del mundo que dejo la corrida
 * anterior. El sintoma fue un A/B de la ganancia en el que las dos fotos eran de escenas distintas (una
 * sala cerrada en vez de la plataforma con la lava) y las dos parecian validas. `cueva` tenia la misma
 * bomba (109.265).</p>
 *
 * <p>Es una puerta de TEXTO y de aritmetica: lee el script, saca los `fill` con coordenadas absolutas,
 * multiplica y compara. No puede detectar los que usan `~` (se cuentan aparte y se declaran). (x_x)</p>
 */
class EscenasFillTest {

    /** El tope de `/fill` de vanilla. */
    private static final int TOPE = 32768;

    @Test
    void ningunFillDeLasEscenasPasaDelTope() throws Exception {
        String script = leerScript();
        Pattern p = Pattern.compile(
                "fill (-?\\d+) (-?\\d+) (-?\\d+) (-?\\d+) (-?\\d+) (-?\\d+)");
        List<String> malos = new ArrayList<>();
        int evaluados = 0;
        int relativos = 0;
        for (String linea : script.split("\\R")) {
            String limpia = linea;
            int c = limpia.indexOf('#');
            if (c >= 0 && limpia.trim().startsWith("#")) {
                continue;                        // un `fill` dentro de un comentario no se ejecuta
            }
            if (limpia.contains("fill ~")) {
                relativos++;
            }
            Matcher m = p.matcher(limpia);
            while (m.find()) {
                long dx = Math.abs(Long.parseLong(m.group(4)) - Long.parseLong(m.group(1))) + 1;
                long dy = Math.abs(Long.parseLong(m.group(5)) - Long.parseLong(m.group(2))) + 1;
                long dz = Math.abs(Long.parseLong(m.group(6)) - Long.parseLong(m.group(3))) + 1;
                long vol = dx * dy * dz;
                evaluados++;
                if (vol > TOPE) {
                    malos.add(vol + " bloques: " + m.group(0));
                }
            }
        }
        assertTrue(evaluados > 40,
                "esperaba decenas de fills en el script, he leido " + evaluados);
        assertTrue(malos.isEmpty(),
                "estos /fill se rechazan EN SILENCIO (tope " + TOPE + ") y la escena se mide sobre el"
                        + " mundo de la corrida anterior: " + malos);
        // Los relativos no se pueden evaluar aqui; si aparecen, se dice (no se esconden).
        assertTrue(relativos <= 2, "fills con coordenadas relativas sin evaluar: " + relativos);
    }

    /** El script vive en la raiz del repo; el test corre con el directorio del modulo. */
    private static String leerScript() throws Exception {
        Path[] candidatos = {
                Path.of("../scripts/luz_captura.ps1"),
                Path.of("scripts/luz_captura.ps1"),
                Path.of("../../scripts/luz_captura.ps1")};
        for (Path p : candidatos) {
            if (Files.exists(p)) {
                return Files.readString(p);
            }
        }
        throw new AssertionError("no encuentro scripts/luz_captura.ps1 desde " + Path.of("").toAbsolutePath());
    }
}
