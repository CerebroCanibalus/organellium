package team.visceral.organellium.gpu;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralMotor;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] C6 PUERTA: <b>EL MOTOR DEL MUNDO</b>.
 *
 * <p>LAS TRES REGLAS (las del General, y las que protegen los mundos viejos):
 * <ol>
 *   <li>un mundo NUEVO con GPU declara {@code coral} y lo escribe;</li>
 *   <li>un mundo que ya declaro {@code coral} sigue siendo coral <b>aunque la GPU desaparezca</b>
 *       (nunca se cambia el terreno de un mundo por detras);</li>
 *   <li>un mundo sin GPU declara {@code cpu} y no se puede convertir en coral despues.</li>
 * </ol>
 * (o_O)
 */
class MotorTest {

    @Test
    void unMundoNuevoConGpuDeclaraCoral(@TempDir Path mundo) throws Exception {
        var d = OrganelliumCoralMotor.decidir(mundo, 1024L, true, 4);
        assertTrue(d.esCoral(), "un mundo nuevo con GPU deberia declarar coral");
        assertTrue(Files.isRegularFile(mundo.resolve(OrganelliumCoralMotor.ARCHIVO)),
                "el descriptor deveria estar escrito en la carpeta del mundo");
        var leido = OrganelliumCoralMotor.decidir(mundo, 1024L, true, 4);
        assertEquals(d, leido, "el descriptor leido tiene que ser el mismo");
    }

    @Test
    void unMundoCoralSigueCoralSinGpu(@TempDir Path mundo) {
        OrganelliumCoralMotor.decidir(mundo, 7L, true, 4);
        var otraVez = OrganelliumCoralMotor.decidir(mundo, 7L, false, 4);
        assertTrue(otraVez.esCoral(),
                "un mundo coral NO puede degradar a CPU al perder la GPU (el terreno cambiaria "
                        + "a mitad) (mu_μ)");
    }

    @Test
    void unMundoSinGpuSeQuedaEnCpu(@TempDir Path mundo) {
        var d = OrganelliumCoralMotor.decidir(mundo, 7L, false, 4);
        assertEquals(OrganelliumCoralMotor.CPU, d.motor(), "sin GPU el motor es cpu");
        var despues = OrganelliumCoralMotor.decidir(mundo, 7L, true, 4);
        assertEquals(OrganelliumCoralMotor.CPU, despues.motor(),
                "un mundo cpu no se convierte en coral al aparecer la GPU (es un mundo viejo)");
    }

    @Test
    void unDescriptorIlegibleNoCambiaElMotorALaCallada(@TempDir Path mundo) throws Exception {
        Files.writeString(mundo.resolve(OrganelliumCoralMotor.ARCHIVO), "{ esto no es json");
        var d = OrganelliumCoralMotor.decidir(mundo, 7L, true, 4);
        assertEquals(OrganelliumCoralMotor.CPU, d.motor(),
                "con el descriptor roto se cae a CPU (no se inventa un motor)");
    }
}
