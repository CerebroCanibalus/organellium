// [DELTA] LUMINA 2.0 D1/D2 (2026-11-20) LA FORMA DEL CHARCO: EL EMISOR Y LA INTERPOLACION.
package team.visceral.organellium.render.lighting;

import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * **LA LUZ LEJANA TIENE QUE SER UNA FORMA, NO UN CUADRO.**
 *
 * <p>Reporte del General (20-11): *"el lago de lava que hiciste deja un cuadro de oscuridad raro y un
 * campo de irradiancia cuadrado feo; si es intencional la irradiancia, debe ser esferico como la
 * luz"*. Las dos causas estaban en el codigo y ninguna era una decision de diseno:</p>
 *
 * <ol>
 *   <li><b>EL EMISOR SE HACIA SOMBRA A SI MISMO.</b> El march de visibilidad arrancaba DENTRO del
 *       bloque emisor (`orgTransmitencia255(ep, ...)` empieza en `i = 1` desde `ep`). En un lago, el
 *       rayo de una lava del FONDO cruza las otras lavas del lago => `tr = 0` => solo iluminan las del
 *       BORDE: el charco sale descentrado y del otro lado queda la banda oscura (la sombra del propio
 *       lago). La luz sale de la SUPERFICIE del emisor: si su bloque es opaco, el rayo arranca un
 *       bloque arriba. Un emisor de AIRE (antorcha) no se toca.</li>
 *   <li><b>EL FAR TIER SE LEIA CON VECINO MAS PROXIMO.</b> `imageLoad(farGather, farTexel(farSlot))`
 *       da el valor de la celda de 8 bloques entera, constante en 8x8x8 => un cuadrado con escalon.
 *       La celda es una MUESTRA de un campo liso y una muestra se interpola (trilinear, 8 esquinas,
 *       con el slot del ANILLO de cada vecina).</li>
 * </ol>
 *
 * <p>Este test es la PUERTA DE TEXTO (el comportamiento se mide con la escena `charco-lago` y un
 * perfil radial) mas la comprobacion de que los pesos del trilinear suman 1 y dan el centro exacto en
 * el centro de la celda: sin eso, la interpolacion oscurece o aclara el charco entero.</p>
 */
class FormaDelCharcoTest {

    private static final Path GATHER = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_far/field_far.csh");
    private static final Path SPLAT = Path.of(
            "src/main/resources/assets/vulkanmod/shaders/basic/field_splat/field_splat.csh");

    private static String leer(Path p) throws Exception {
        return Files.readString(p);
    }

    /**
     * **D1: el rayo arranca en la SUPERFICIE del emisor opaco.** (o_-)
     *
     * <p>Si vuelve a arrancar en `ep`, un lago de lava se auto-sombrea y el charco se va a un borde.
     * Se exigen las tres piezas: la regla (`opacidadRel`), el desplazamiento (un bloque arriba) y que
     * la transmitencia use el punto NUEVO, no el viejo.</p>
     */
    @Test
    void elEmisorOpacoLanzaSuRayoDesdeLaSuperficie() throws Exception {
        String src = leer(GATHER);
        assertTrue(src.contains("opacidadRel(ep, orgSec)"),
                "el gather tiene que preguntar si el bloque emisor es OPACO antes de decidir la altura");
        assertTrue(src.contains("ep + ivec3(0, 1, 0)"),
                "un emisor opaco emite desde la cara de arriba (un bloque mas), no desde su centro");
        assertTrue(src.contains("orgTransmitencia255(epLuz, center"),
                "la visibilidad se traza desde `epLuz`: si se traza desde `ep` el lago se tapa a si mismo");
        assertFalse(src.contains("orgTransmitencia255(ep, center"),
                "quedo el camino viejo: el emisor se auto-sombrea");
    }

    /**
     * **D2: el far tier se interpola (8 esquinas del anillo).** (o_-)
     *
     * <p>La lectura de una sola celda es lo que dibuja el cuadrado de 8 bloques. Se exige que se lean
     * las OCHO vecinas por `farRingSlot(orgCell + cell + d)` (el anillo, o la vecina de la frontera
     * seria la de otro sitio) y que el camino viejo no quede.</p>
     */
    @Test
    void elFarTierSeLeeTrilinearYPorElAnillo() throws Exception {
        String src = leer(SPLAT);
        assertTrue(src.contains("farRingSlot(orgCell + cell + d)"),
                "cada esquina del trilinear se resuelve por el ANILLO de su celda");
        assertTrue(src.contains("for (int k = 0; k < 8; k++)"),
                "trilinear = 8 esquinas");
        assertFalse(src.contains("vec4 farSample = imageLoad(farGather, farTexel(farSlot));"),
                "quedo la lectura de UNA celda (el cuadrado de 8 bloques)");
    }

    /** Los pesos del trilinear, tal cual el shader. (o_-) */
    private static double[] pesos(double fx, double fy, double fz) {
        double ax = Math.abs(fx);
        double ay = Math.abs(fy);
        double az = Math.abs(fz);
        double[] w = new double[8];
        double sum = 0.0;
        for (int k = 0; k < 8; k++) {
            double wx = ((k & 1) != 0) ? ax : (1.0 - ax);
            double wy = ((k & 2) != 0) ? ay : (1.0 - ay);
            double wz = ((k & 4) != 0) ? az : (1.0 - az);
            w[k] = wx * wy * wz;
            sum += w[k];
        }
        assertEquals(1.0, sum, 1e-9,
                "los 8 pesos suman 1 (si no, el charco entero se apaga o se enciende)");
        return w;
    }

    /**
     * **En el centro de la celda la interpolacion es EXACTA y en la cara es la media.** (o_-)
     *
     * <p>Sin esto, "trilinear" puede estar interpolando con pesos que no suman 1 y el charco se
     * oscurece en las fronteras (un anillo oscuro de 8 bloques que sigue al jugador).</p>
     */
    @Test
    void losPesosDelTrilinearSumanUnoYEnElCentroEsLaCelda() {
        double[] centro = pesos(0.0, 0.0, 0.0);
        assertEquals(1.0, centro[0], 1e-9, "en el centro de la celda solo cuenta la celda");
        double[] mitad = pesos(0.5, 0.0, 0.0);
        assertEquals(0.5, mitad[0], 1e-9, "en la cara, la celda pesa la mitad");
        assertEquals(0.5, mitad[1], 1e-9, "en la cara, la vecina pesa la otra mitad");
        pesos(0.25, -0.5, 0.5);
        pesos(-0.5, -0.5, -0.5);
    }
}
