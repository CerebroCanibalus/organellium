// [DELTA] LUMINA PERF (2026-12-03) - Module: neoforge
//
// LA PUERTA DEL ORIGEN VERTICAL DE LA LUZ DINAMICA.
//
// EL DEFECTO (reporte del General): "la luz dinamica sale de abajo de los jugadores y entidades en
// vez de arriba, es decir, de sus pies". El ancla estaba a +0,9 (la cadera del jugador) y a
// `bbHeight*0.6` (la cadera del mob, casi el suelo en un mob bajo): el charco caia a los pies y el
// cuerpo quedaba por ENCIMA de la fuente.
//
// LO QUE FIJA ESTA PUERTA:
//   1. la MANO usa la altura de los OJOS (`getEyeY()`), no la cadera;
//   2. la CUBETA DE LAVA tambien;
//   3. la ENTIDAD pone su fuente en el CUARTO SUPERIOR de su caja (coeficiente >= 0,75), que es la
//      propiedad que importa: si alguien lo baja de 0,5 la luz vuelve a los pies.
//
// El coeficiente se LEE DEL CODIGO (no se repite aqui): asi la puerta mide la propiedad con el
// valor real y no con una copia que podria quedarse atras. ASCII puro. (^o^)
package team.visceral.organellium.render.chunk;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

class DynLightOrigenTest {

    private static final Path FUENTE = Path.of(
            "src/main/java/team/visceral/organellium/render/chunk/DynLightSource.java");

    /** `ent.getY() + ent.getBbHeight() * 0.85` -> captura el coeficiente. */
    private static final Pattern COEFICIENTE = Pattern.compile(
            "ent\\.getY\\(\\)\\s*\\+\\s*ent\\.getBbHeight\\(\\)\\s*\\*\\s*([0-9.]+)");

    @Test
    void laLuzDinamicaSaleDeArribaDelCuerpoNoDeLosPies() throws Exception {
        String src = new String(Files.readAllBytes(FUENTE), StandardCharsets.UTF_8).replace("\r", "");

        // (1) la mano del jugador: ojos, no cadera.
        assertTrue(src.contains("double hy = mc.player.getEyeY();"),
                "la fuente de la mano tiene que ir a la altura de los OJOS (getEyeY)");
        assertFalse(src.contains("mc.player.getY() + 0.9"),
                "quedo el ancla vieja de la CADERA (+0,9): la luz vuelve a salir de los pies");

        // (2) la cubeta de lava: la misma regla.
        assertTrue(src.contains(
                "DynLightCandidates.offer(mc.player.getX(), mc.player.getEyeY(), mc.player.getZ(),"),
                "la cubeta de lava tiene que usar getEyeY como la antorcha en la mano");

        // (3) las entidades: el coeficiente REAL del codigo deja la fuente en el cuarto superior.
        Matcher m = COEFICIENTE.matcher(src);
        assertTrue(m.find(), "no encuentro `ent.getY() + ent.getBbHeight() * <coef>`");
        double coef = Double.parseDouble(m.group(1));
        assertTrue(coef >= 0.75,
                "la fuente de la entidad va en el CUARTO SUPERIOR de la caja (coef >= 0,75); leido "
                        + coef + " => el charco cae a los pies");
        assertTrue(coef <= 1.0, "la fuente no puede salir por encima de la caja (coef <= 1,0); leido "
                + coef);
        // La propiedad, con alturas REALES de mobs: la fuente queda por ENCIMA del centro.
        for (double alto : new double[]{1.95, 1.80, 1.30, 0.70}) {
            double alturaFuente = alto * coef;
            assertTrue(alturaFuente > alto * 0.5,
                    "con caja de " + alto + " la fuente sale a " + alturaFuente
                            + ", por debajo del centro: la luz vuelve a los pies");
        }
    }
}
