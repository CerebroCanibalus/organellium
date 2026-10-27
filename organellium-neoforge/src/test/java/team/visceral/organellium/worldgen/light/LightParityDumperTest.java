// [DELTA] Organellium (2026-10-08) - Module: neoforge
package team.visceral.organellium.worldgen.light;

import net.minecraft.world.level.chunk.DataLayer;
import org.junit.jupiter.api.Test;

import java.util.zip.CRC32;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Contrato LUX-0 del canon de digest por seccion: cero side-effects (nunca materializa),
 * canonicidad homogeneo&lt;-&gt;materializado-uniforme, sensibilidad a contenido mixto.
 */
public class LightParityDumperTest {

    private static int digest(DataLayer dl) {
        CRC32 crc = new CRC32();
        LightParityDumper.updateDigest(crc, dl);
        return (int) crc.getValue();
    }

    @Test
    void nuloVersusVacioSonDistintos() {
        CRC32 nulo = new CRC32();
        LightParityDumper.updateDigest(nulo, null);
        assertNotEquals((int) nulo.getValue(), digest(new DataLayer()));
    }

    @Test
    void homogeneoNoSeMaterializa() {
        DataLayer dl = new DataLayer(); // data == null, defaultValue == 0
        digest(dl);
        // Si el digest llamara getData(), data pasaria a no-nulo y isEmpty() seria false.
        assertTrue(dl.isEmpty(), "el dump NO debe materializar un DataLayer homogeneo");
        assertTrue(dl.isDefinitelyHomogenous());
    }

    @Test
    void homogeneoPorValorCanonico() {
        assertEquals(digest(new DataLayer(15)), digest(new DataLayer(15)));
        assertNotEquals(digest(new DataLayer(15)), digest(new DataLayer(14)));
    }

    @Test
    void materializadoUniformeCanonicoConHomogeneo() {
        // fill(7) materializado (todos los nibbles = 7) DEBE producir el mismo digest
        // que el objeto homogeneo defaultValue=7: canon POR VALOR, no por representacion.
        DataLayer homog = new DataLayer(7);
        DataLayer uniform = new DataLayer(new byte[2048]);
        for (int i = 0; i < 2048; i++) {
            uniform.getData()[i] = (byte) 0x77;
        }
        assertEquals(digest(homog), digest(uniform),
                "homogeneo fill(7) y materializado todo-7 deben ser canonicos");
        // Mixto = materializado con una sola celda escrita (resto 0) -> distinto.
        DataLayer mixto = new DataLayer();
        mixto.set(0, 0, 0, 7);
        assertNotEquals(digest(uniform), digest(mixto));
    }

    @Test
    void mixtoSensibleAlContenido() {
        DataLayer a = new DataLayer(new byte[2048]);
        DataLayer b = new DataLayer(new byte[2048]);
        a.getData()[10] = 0x12;
        b.getData()[10] = 0x13;
        assertNotEquals(digest(a), digest(b));
        // mismo contenido = mismo digest
        DataLayer c = new DataLayer(new byte[2048]);
        c.getData()[10] = 0x12;
        assertEquals(digest(a), digest(c));
    }
}
