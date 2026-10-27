// [DELTA] Organellium (2026-10-23) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumRngPosicional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * [DELTA] PUERTA DEL AZAR POSICIONAL (2026-10-23): la cuenta a mano es <b>bit a bit</b> la de
 * vanilla.
 *
 * <p>POR QUE: el acuifero pide el centro de ~825 celdas de su rejilla por celda de 16 chunks, y
 * cada una hacia {@code random.at(gx, gy, gz)} = un {@code LegacyRandomSource} nuevo (con su
 * {@code AtomicLong}) solo para tres {@code nextInt}. Se sustituyo por
 * {@link OrganelliumRngPosicional} para poder hacerlo tambien en OpenCL (donde no se puede
 * construir un objeto) =&gt; aqui se compara contra el {@code RandomSource} de VERDAD.
 *
 * <p>Y NO es cosmetico: un desacuerdo de 1 en el centro de una celda del acuifero cambia el nivel o
 * el tipo de un acuifero entero (agua donde va lava).
 */
class RngPosicionalTest {

    @Test
    void laCuentaAManoEsLaDeVanilla() {
        // Tres semillas distintas (el factory del mundo es UNA, pero el AT puede dar cualquiera).
        long[] semillas = {0L, 123456789L, -9876543210123L};
        OrganelliumRngPosicional.Rng rng = new OrganelliumRngPosicional.Rng();
        int muestras = 0;
        for (long semilla : semillas) {
            for (int gz = -40; gz <= 40; gz++) {
                for (int gx = -40; gx <= 40; gx++) {
                    for (int gy = -3; gy <= 30; gy++) {
                        RandomSource rs = new LegacyRandomSource(Mth.getSeed(gx, gy, gz) ^ semilla);
                        int cx = gx * 16 + rs.nextInt(10);
                        int cy = gy * 12 + rs.nextInt(9);
                        int cz = gz * 16 + rs.nextInt(10);

                        rng.reiniciar(semilla ^ Mth.getSeed(gx, gy, gz));
                        int mx = gx * 16 + rng.nextInt(10);
                        int my = gy * 12 + rng.nextInt(9);
                        int mz = gz * 16 + rng.nextInt(10);

                        assertEquals(cx, mx, "centro X distinto en (" + gx + "," + gy + "," + gz
                                + ") semilla=" + semilla);
                        assertEquals(cy, my, "centro Y distinto en (" + gx + "," + gy + "," + gz
                                + ") semilla=" + semilla);
                        assertEquals(cz, mz, "centro Z distinto en (" + gx + "," + gy + "," + gz
                                + ") semilla=" + semilla);
                        muestras++;
                    }
                }
            }
        }
        assertEquals(3 * 81 * 81 * 34, muestras, "no se recorrio la rejilla esperada");
    }

    @Test
    void laSemillaSeLeeDelFactoryDeVanilla() {
        // El factory real del `RandomState` es un `LegacyPositionalRandomFactory`; si el AT no
        // estuviera, `semillaDe` devolveria null y el acuifero no podria ir a la GPU.
        var factory = new LegacyRandomSource(42L).forkPositional();
        Long semilla = OrganelliumRngPosicional.semillaDe(factory);
        assertNotNull(semilla, "no se pudo leer `seed` del factory (¿falta el AT?) (o_O)");
        // Y tiene que ser la MISMA que usa el factory: `at()` mezcla `Mth.getSeed` con ella.
        RandomSource esperado = factory.at(3, 7, 11);
        RandomSource mio = new LegacyRandomSource(semilla ^ Mth.getSeed(3, 7, 11));
        assertEquals(esperado.nextInt(1000), mio.nextInt(1000), "la semilla leida no es la del "
                + "factory");
        assertEquals(esperado.nextInt(1000), mio.nextInt(1000), "el LCG no continua igual");
    }
}
