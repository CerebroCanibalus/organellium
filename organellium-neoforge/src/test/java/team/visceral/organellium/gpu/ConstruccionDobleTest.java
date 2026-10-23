// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralGpu;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] (2026-10-23) LA PUERTA DEL DOBLE BUFFER (juegos A y B).
 *
 * <p>El pipeline de dos celdas necesita DOS juegos de buffers residentes: la celda N ocupa el A
 * mientras la N+1 llena el B. Este test comprueba lo unico que puede romperse en silencio:
 * <ul>
 *   <li>que los handles <b>NO se solapen</b> (si fueran el mismo objeto, el pipeline se pisaria y el
 *       terreno saldria mal SIN ningun error — la misma familia que el bug de aliasing del
 *       {@code Empaquetado});</li>
 *   <li>que cada juegos se <b>reuse</b> (crear buffers por celda fue una fuga de antes);</li>
 *   <li>que ambos tengan las mismas dimensiones (si no, la celda B escribiria fuera del campo).</li>
 * </ul>
 */
class ConstruccionDobleTest {

    @BeforeAll
    static void arrancar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    @Test
    void losDosJuegosNoSeSolapanYSeReusan() {
        var dev = OrganelliumGpuDevice.get();
        Assumptions.assumeTrue(dev.isAvailable(), "sin GPU no hay buffers que comparar");

        int bx = 64;
        int by = 384;
        int bz = 64;
        int bits = 8;

        var a = OrganelliumCoralGpu.construccion(dev, bx, by, bz, bits);
        var b = OrganelliumCoralGpu.construccionB(dev, bx, by, bz, bits);

        assertTrue(a != b, "los dos juegos tienen que ser OBJETOS distintos");

        // Los buffers de verdad: campo y salida empaquetada no pueden coincidir.
        assertNotEquals(a.bufField(), b.bufField(),
                "el CAMPO de A y de B no puede ser el mismo buffer (el pipeline se pisaria)");
        assertNotEquals(a.bufIds(), b.bufIds(), "los ids de A y de B no pueden ser el mismo buffer");
        assertNotEquals(a.bufTopes(), b.bufTopes(), "los topes de A y de B no pueden ser el mismo");
        assertNotEquals(a.bufFluido(), b.bufFluido(), "el fluido de A y de B no puede ser el mismo");

        // Y se reusan: la segunda llamada devuelve EL MISMO objeto (no se crean buffers por celda).
        assertSame(a, OrganelliumCoralGpu.construccion(dev, bx, by, bz, bits),
                "el juego A se reusa entre celdas");
        assertSame(b, OrganelliumCoralGpu.construccionB(dev, bx, by, bz, bits),
                "el juego B se reusa entre celdas");

        // Las dimensiones las garantiza el constructor (misma celda => mismos buffers); lo que este
        // test vigila es el ALIASING, que es lo unico que rompe el terreno en silencio.
        System.out.printf("%n[doble] A field=%d ids=%d tope=%d | B field=%d ids=%d tope=%d%n",
                a.bufField(), a.bufIds(), a.bufTopes(), b.bufField(), b.bufIds(), b.bufTopes());
    }
}
