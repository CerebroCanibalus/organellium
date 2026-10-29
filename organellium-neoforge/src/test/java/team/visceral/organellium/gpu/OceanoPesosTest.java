// [DELTA] (2026-10-29) - Module: neoforge
package team.visceral.organellium.gpu;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.tags.BiomeTags;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralCuadro;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRinon;
import team.visceral.organellium.worldgen.gpu.OrganelliumOceano;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * [DELTA] V2 - PUERTA DE LA CUENTA (SIN GPU): el desplazamiento por columna es EXACTO.
 *
 * <p>QUE SE PRUEBA: que {@code pesos} devuelve el entero pedido (bilinear por quart, rampa de
 * costa sobre la superficie preliminar CACHEADA a proposito, clamp de la rampa, clamp de
 * profundidad) y que {@code bajarEnAlturas} aplica la MISMA regla del kernel (h &lt; 0 no se
 * toca; h + d &lt; 0 acota a 0; d = 0 no se toca) para que el espejo de CPU y el camino por
 * bloques NO puedan discrepar del kernel por un redondeo: el redondeo pasa UNA vez, en host, y
 * los dos consumen el mismo entero.
 *
 * <p>LA ESCENA: celda 16x16 (base 0), nivel de agua 63, superficie preliminar CACHEADA en la
 * Memoria a mano (el barrido de la GPU nunca se consulta: el test no mide ruido, mide la
 * CUENTA).
 *
 * <p>SIN BOOT DE VANILLA: los fakes de bioma no tocan el registro (valor null, solo
 * {@code is(TagKey)}); no hay ruido, no hay paleta. Test de Java puro, milisegundos. (o_O)
 */
class OceanoPesosTest {

    @BeforeEach
    void encender() {
        System.setProperty("organellium.oceanos.profundidad", "8");
        System.setProperty("organellium.oceanos.transicion", "48");
    }

    @AfterEach
    void apagar() {
        System.clearProperty("organellium.oceanos.profundidad");
        System.clearProperty("organellium.oceanos.transicion");
    }

    private static Holder<Biome> oceano() {
        return BiomaFalso.sinValor(Biomes.DEEP_OCEAN, Set.of(BiomeTags.IS_OCEAN));
    }

    private static Holder<Biome> tierra() {
        return BiomaFalso.sinValor(Biomes.PLAINS, Set.of());
    }

    private static OrganelliumCoralCuadro.Ajustes ajustes(
            OrganelliumCoralCuadro.BiomaDeColumna bioma, int sup) {
        var mem = new OrganelliumCoralRinon.Memoria();
        for (int wz = -4; wz <= 16; wz += 4) {
            for (int wx = -4; wx <= 16; wx += 4) {
                mem.superficie(BlockPos.asLong(wx, 0, wz), sup);
            }
        }
        var global = new OrganelliumGpuRinon.AguaGlobal(0, 63, 1);
        return new OrganelliumCoralCuadro.Ajustes(null, null, null, global,
                -64, 384, 8, null, -64, 384, null, 0.0, 0, bioma, mem);
    }

    private static OrganelliumCoralCuadro.BiomaDeColumna oceanoTodo() {
        var oc = oceano();
        return (x, z, y) -> oc;
    }

    /** El mar empieza en wz &gt;= 8 (los nodos de quart desde el 3; mitad y mitad por Z). */
    private static OrganelliumCoralCuadro.BiomaDeColumna marAlSur() {
        var oc = oceano();
        var ti = tierra();
        return (x, z, y) -> z >= 8 ? oc : ti;
    }

    @Test
    void elDesplazamientoEsMenosLaProfundidadConRampaUno() {
        // sup=15, nivel=63, trans=48: rampa = 48/48 = 1.0 exacto; mascara todo oceano.
        var desp = OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(oceanoTodo(), 15));
        assertEquals(256, desp.length, "un desplazamiento por columna");
        for (int i = 0; i < desp.length; i++) {
            assertEquals(-8, desp[i], "rampa saturada a 1.0: desp = -prof, col " + i);
        }
    }

    @Test
    void laRampaDeCostaDaMitad() {
        // sup=15, nivel=63, trans=96: rampa = 0.5 exacto => desp = -4 en toda la celda.
        System.setProperty("organellium.oceanos.transicion", "96");
        var desp = OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(oceanoTodo(), 15));
        for (int i = 0; i < desp.length; i++) {
            assertEquals(-4, desp[i], "rampa 0.5: desp = -prof/2, col " + i);
        }
    }

    @Test
    void laSuperficieEncimaDelNivelDeAguaNoSeToca() {
        var desp = OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(oceanoTodo(), 80));
        for (int i = 0; i < desp.length; i++) {
            assertEquals(0, desp[i], "80 sobre el mar: rampa 0, tierra intacta, col " + i);
        }
    }

    @Test
    void laProfundidadSeClampaaVeinticuatro() {
        System.setProperty("organellium.oceanos.profundidad", "99");
        // prof pedida 99 -> clamp 24; trans 48, sup 15 -> rampa 1.0 => desp = -24.
        var desp = OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(oceanoTodo(), 15));
        for (int i = 0; i < desp.length; i++) {
            assertEquals(-24, desp[i], "clamp de profundidad a 24, col " + i);
        }
    }

    @Test
    void elSesgoApagadoNoHaceNada() {
        System.clearProperty("organellium.oceanos.profundidad");
        assertNull(OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(oceanoTodo(), 15)),
                "profundidad 0: sin desplazamiento");
    }

    @Test
    void sinBiomaNoHaceNada() {
        assertNull(OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(null, 15)),
                "bioma null: sin desplazamiento");
    }

    @Test
    void laMascaraBilinearMezclaMitadEnLaFronteraDelQuart() {
        System.setProperty("organellium.oceanos.transicion", "96");
        // rz=0  -> fz=1.0   (nodos 1/1, tierra)    -> o=0
        // rz=6  -> fz=2.5   (nodo 2 tierra, 3 mar) -> o=0.5
        // rz=12 -> fz=4.0   (nodo 4 mar)           -> o=1
        // sup=15 uniforme -> rampa 0.5 => desp = round(-8 * o * 0.5)
        var desp = OrganelliumOceano.pesos(0, 0, 16, 16, ajustes(marAlSur(), 15));
        assertEquals(0, desp[0 + 16 * 0], "tierra pura");
        assertEquals(-2, desp[0 + 16 * 6], "frontera del quart: bilinear 0.5 en Z");
        assertEquals(-4, desp[0 + 16 * 12], "mar puro con rampa 0.5");
        assertEquals(0, desp[5 + 16 * 0], "la mascara es por Z: fila norte intacta");
        assertEquals(-4, desp[5 + 16 * 12], "la mascara es por Z: fila sur llena");
    }

    @Test
    void bajarEnAlturasAplicaLaMismaReglaDelKernel() {
        var alturas = new int[]{8, -1, 200};
        var desp = new int[]{-8, -3, -250};
        OrganelliumOceano.bajarEnAlturas(alturas, desp);
        assertEquals(0, alturas[0], "8 - 8 = 0");
        assertEquals(-1, alturas[1], "sin corona (h=-1) NO se toca");
        assertEquals(0, alturas[2], "200 - 250 se acota a 0 (igual que el kernel)");

        var dos = new int[]{7, 7};
        OrganelliumOceano.bajarEnAlturas(dos, new int[]{0, 0});
        assertEquals(7, dos[0], "d = 0: la columna no se toca (salida temprana)");
        assertEquals(7, dos[1], "d = 0: la columna no se toca (salida temprana)");

        var tres = new int[]{9, 9};
        OrganelliumOceano.bajarEnAlturas(tres, null);
        assertEquals(9, tres[0], "desp null (sesgo apagado): nada");
        assertEquals(9, tres[1], "desp null (sesgo apagado): nada");
    }

    @Test
    void laCuentaEsDeterministaEntreLlamadas() {
        System.setProperty("organellium.oceanos.transicion", "96");
        var a = ajustes(marAlSur(), 15);
        var uno = OrganelliumOceano.pesos(0, 0, 16, 16, a);
        var dos = OrganelliumOceano.pesos(0, 0, 16, 16, a);
        for (int i = 0; i < uno.length; i++) {
            assertEquals(uno[i], dos[i], "determinismo estricto en la columna " + i);
        }
    }
}
