// [DELTA] BRUJULA (2026-12-19) - LA PUERTA DEL ORDEN.
//
// Lo unico que se puede probar sin mundo es LO QUE DECIDE LA PARIDAD: que el anillo de candidatos
// de RandomSpread tenga EXACTAMENTE el orden del bucle de vanilla y que la espiral de biomas,
// agrupada por anillos, sea EL MISMO RECORRIDO que `BlockPos.spiralAround`. Si ese orden cambia,
// `/locate` podria devolver otra estructura/bioma en un empate (el "primero encontrado" de vanilla).
// Tambien vigila que los dos mixins existen y que el kill-switch esta en el codigo. (o_-)
package team.visceral.organellium.worldgen.busqueda;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BrujulaTest {

    private static final Path MIXIN_ESTRUCTURAS = Path.of(
            "src/main/java/team/visceral/organellium/worldgen/mixin/server/BrujulaEstructurasMixin.java");
    private static final Path MIXIN_BIOMA = Path.of(
            "src/main/java/team/visceral/organellium/worldgen/mixin/server/BrujulaBiomaMixin.java");

    /**
     * El anillo k de RandomSpread: mismo conteo y MISMO ORDEN que el bucle de
     * `ChunkGenerator.getNearestGeneratedStructure` (j exterior, i interior, solo el borde). (o_-)
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 3, 5, 10, 100})
    void elAnilloDeCandidatosTieneElOrdenDeVanilla(int k) {
        List<int[]> esperado = new ArrayList<>();
        for (int j = -k; j <= k; j++) {
            boolean bordeJ = j == -k || j == k;
            for (int i = -k; i <= k; i++) {
                boolean bordeI = i == -k || i == k;
                if (bordeJ || bordeI) {
                    esperado.add(new int[]{j, i});
                }
            }
        }
        int[][] obtenido = Brujula.celdasAnillo(k);
        assertEquals(k == 0 ? 1 : 8 * k, obtenido.length, "conteo del anillo " + k);
        assertEquals(esperado.size(), obtenido.length);
        for (int n = 0; n < esperado.size(); n++) {
            assertEquals(esperado.get(n)[0], obtenido[n][0], "x de la celda " + n + " en k=" + k);
            assertEquals(esperado.get(n)[1], obtenido[n][1], "z de la celda " + n + " en k=" + k);
        }
    }

    /**
     * La espiral agrupada por anillos, aplanada, es EL MISMO RECORRIDO que `BlockPos.spiralAround`
     * (mismo punto en cada indice) y cada anillo r es exactamente la corona de Chebyshev r. (o_-)
     */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 2, 4, 9, 20})
    void laEspiralAgrupadaEsElMismoRecorrido(int pasos) {
        List<int[]> plana = new ArrayList<>();
        List<List<int[]>> anillos = Brujula.anillosDeEspiral(pasos);
        assertEquals(pasos + 1, anillos.size(), "un anillo por radio");
        for (int r = 0; r <= pasos; r++) {
            List<int[]> anillo = anillos.get(r);
            assertEquals(r == 0 ? 1 : 8 * r, anillo.size(), "tamano de la corona " + r);
            for (int[] c : anillo) {
                assertEquals(r, Math.max(Math.abs(c[0]), Math.abs(c[1])), "celda fuera de su corona");
                plana.add(c);
            }
        }
        int n = 0;
        for (BlockPos.MutableBlockPos mp : BlockPos.spiralAround(BlockPos.ZERO, pasos, Direction.EAST, Direction.SOUTH)) {
            assertTrue(n < plana.size(), "la espiral de vanilla tiene mas puntos (" + n + ")");
            assertEquals(mp.getX(), plana.get(n)[0], "x distinto en el paso " + n);
            assertEquals(0, mp.getY(), "la espiral es plana");
            assertEquals(mp.getZ(), plana.get(n)[1], "z distinto en el paso " + n);
            n++;
        }
        assertEquals(plana.size(), n, "la espiral de vanilla tiene menos puntos");
    }

    /** Los dos engaches existen, llaman a la Brujula y el interruptor se lee del flag. (o_-) */
    @Test
    void losEnganchesExistenYRespetanElKillSwitch() throws Exception {
        String est = Files.readString(MIXIN_ESTRUCTURAS);
        String bio = Files.readString(MIXIN_BIOMA);
        assertTrue(est.contains("@Mixin(ChunkGenerator.class)") && est.contains("Brujula.buscarEstructura"));
        assertTrue(est.contains("b.concluyente()") && est.contains("cir.setReturnValue(b.par())"));
        assertTrue(bio.contains("@Mixin(ServerLevel.class)") && bio.contains("Brujula.buscarBioma"));
        assertTrue(bio.contains("b.concluyente()") && bio.contains("cir.setReturnValue(b.par())"));
        assertTrue(est.contains("if (!Brujula.activa())"), "kill-switch en el mixin de estructuras");
        assertTrue(bio.contains("if (!Brujula.activa())"), "kill-switch en el mixin de biomas");
        String brujula = Files.readString(Path.of(
                "src/main/java/team/visceral/organellium/worldgen/busqueda/Brujula.java"));
        assertTrue(brujula.contains("\"organellium.brujula\""), "la clave del flag");
        assertTrue(brujula.contains(".parallel()"), "la estructura se reparte en paralelo");
        assertTrue(brujula.contains("parallelStream()"), "el bioma se reparte en paralelo");
        assertTrue(brujula.contains("checkStructurePresence"), "el almacen se consulta antes de devolver");
    }
}
