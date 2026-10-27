package team.visceral.organellium.gpu;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.SurfaceRules;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralReglas;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuDevice;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] C4 PUERTA (el coral): <b>LAS REGLAS DE SUPERFICIE</b> (la hierba, la tierra, la grava).
 *
 * <p>DOS PUERTAS, con dos preguntas distintas:
 * <ol>
 *   <li><b>la transcripcion</b>: el kernel CL (el arbol de reglas compilado + la maquina de
 *       estados por columna) da EXACTAMENTE lo mismo que la referencia de CPU (que recorre los
 *       nodos de vanilla en Java). Caza el error de emision (un signo, un indice, un orden).</li>
 *   <li><b>la semantica</b>: con las reglas DE VERDAD del overworld
 *       ({@code SurfaceRuleData.overworld()}), una llanura tiene que dar <b>hierba arriba, tres
 *       de tierra y piedra debajo</b> (la firma del terreno de vanilla) y el fondo del agua tiene
 *       que dar <b>grava</b>. Es la puerta que un emisor "que compila" no pasaria.</li>
 * </ol>
 *
 * <p>LAS TABLAS son sinteticas (profundidad=3, sin ruido, sin biomas): el objetivo es la maquina
 * de estados, no el ruido. Los valores esperados salen de leer
 * {@code SurfaceRuleData.overworldLike} al pie de la letra (ON_FLOOR = stoneDepth(0,false,0),
 * UNDER_FLOOR = stoneDepth(0,true,0) =&gt; con profundidad 3 la tierra llega hasta el 4?? bloque).
 */
class ReglasTest {

    private static final int BX = 16;
    private static final int BY = 64;
    private static final int BZ = 16;
    private static final int Y0 = 32;
    private static final int CORONA_MUNDO = 63;
    private static final int MIN_GEN_Y = -64;
    private static final int GEN_DEPTH = 384;

    private static final int AIRE = 0;
    private static final int ROCA = 1;
    private static final int AGUA = 2;
    private static final int LAVA = 3;
    private static final int ARENA = 4;
    private static final int GRAVA = 5;
    private static final int TIERRA = 6;
    private static final int HIERBA = 7;

    private static Map<BlockState, Integer> paleta;
    private static Object reglas;

    @BeforeAll
    static void preparar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        paleta = new HashMap<>();
        paleta.put(Blocks.AIR.defaultBlockState(), AIRE);
        paleta.put(Blocks.STONE.defaultBlockState(), ROCA);
        paleta.put(Blocks.WATER.defaultBlockState(), AGUA);
        paleta.put(Blocks.LAVA.defaultBlockState(), LAVA);
        paleta.put(Blocks.SAND.defaultBlockState(), ARENA);
        paleta.put(Blocks.GRAVEL.defaultBlockState(), GRAVA);
        paleta.put(Blocks.DIRT.defaultBlockState(), TIERRA);
        paleta.put(Blocks.GRASS_BLOCK.defaultBlockState(), HIERBA);
        reglas = net.minecraft.data.worldgen.SurfaceRuleData.overworld();
        OrganelliumCoralReglas.indexar(reglas);
    }

    private static boolean gpuAvailable() {
        try {
            return OrganelliumGpuDevice.get().isAvailable();
        } catch (Throwable t) {
            return false;
        }
    }

    /** La base: roca hasta la corona y aire arriba (una llanura plana). */
    private static byte[] base() {
        byte[] b = new byte[BX * BY * BZ];
        for (int z = 0; z < BZ; z++) {
            for (int x = 0; x < BX; x++) {
                for (int y = 0; y < BY; y++) {
                    b[x + BX * (y + BY * z)] = (Y0 + y <= CORONA_MUNDO) ? (byte) ROCA : (byte) AIRE;
                }
            }
        }
        return b;
    }

    private static int[] corona() {
        int[] c = new int[BX * BZ];
        for (int i = 0; i < c.length; i++) {
            c[i] = CORONA_MUNDO - Y0;
        }
        return c;
    }

    private static OrganelliumCoralReglas.Tablas tablas(int ruidosPorCol, int minSuperficie) {
        int n = BX * BZ;
        int[] prof = new int[n];
        float[] sec = new float[n];
        int[] min = new int[n];
        long[] bits = new long[n];
        java.util.Arrays.fill(prof, 3);
        java.util.Arrays.fill(min, minSuperficie);
        return new OrganelliumCoralReglas.Tablas(prof, sec, min, bits,
                new float[n * Math.max(1, ruidosPorCol)], ruidosPorCol);
    }

    @Test
    void elKernelCoincideConLaReferenciaDeCpu() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var prog = OrganelliumCoralReglas.compilar(reglas, paleta, MIN_GEN_Y, GEN_DEPTH);
        var t = tablas(prog.ruidosPorColumna(), 60);
        byte[] gpu = base();
        OrganelliumCoralReglas.aplicar(OrganelliumGpuDevice.get(), prog, t, gpu, corona(),
                BX, BY, BZ, 0, Y0, 0, ROCA, AGUA, LAVA, AIRE);

        byte[] cpu = OrganelliumCoralReglas.aplicarEnCpu(reglas, paleta, t, base(), corona(),
                BX, BY, BZ, 0, Y0, 0, ROCA, AGUA, LAVA, AIRE, ReglasTest::fabrica,
                MIN_GEN_Y, GEN_DEPTH);

        int distintos = 0;
        int primerDistinto = -1;
        for (int i = 0; i < gpu.length; i++) {
            if (gpu[i] != cpu[i]) {
                distintos++;
                if (primerDistinto < 0) {
                    primerDistinto = i;
                }
            }
        }
        System.out.println("[ReglasTest] ruidos=" + prog.ruidosPorColumna()
                + " biomas=" + prog.condicionesDeBioma() + " distintos=" + distintos);
        assertEquals(0, distintos, "el kernel de reglas no coincide con la referencia de CPU: "
                + distintos + " bloques (el primero en el indice " + primerDistinto + ") (o_O)");
    }

    @Test
    void laLlanuraDaLaSuperficieDeVanilla() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var prog = OrganelliumCoralReglas.compilar(reglas, paleta, MIN_GEN_Y, GEN_DEPTH);
        var t = tablas(prog.ruidosPorColumna(), 60);
        byte[] out = base();
        OrganelliumCoralReglas.aplicar(OrganelliumGpuDevice.get(), prog, t, out, corona(),
                BX, BY, BZ, 0, Y0, 0, ROCA, AGUA, LAVA, AIRE);

        // La columna (0,0): la firma de una llanura de vanilla.
        //  y=63 hierba (ON_FLOOR + agua(-1,0) + la rama final del arbol)
        //  y=62..60 tierra (UNDER_FLOOR con profundidad 3)
        //  y=59 piedra (fuera de la piel de superficie)
        assertEquals(HIERBA, out[idx(0, CORONA_MUNDO - Y0, 0)],
                "la superficie de una llanura deberia ser hierba (???????????)");
        for (int y = CORONA_MUNDO - 3; y < CORONA_MUNDO; y++) {
            assertEquals(TIERRA, out[idx(0, y - Y0, 0)],
                    "debajo de la hierba deberia haber tierra (y=" + y + ") (mu_??)");
        }
        assertEquals(ROCA, out[idx(0, CORONA_MUNDO - 4 - Y0, 0)],
                "mas abajo deberia quedar piedra (la piel de superficie son 4 bloques)");

        // Todas las columnas igual: la tabla es plana y el arbol es determinista.
        int hierba = 0;
        for (int z = 0; z < BZ; z++) {
            for (int x = 0; x < BX; x++) {
                if (out[idx(x, CORONA_MUNDO - Y0, z)] == HIERBA) {
                    hierba++;
                }
            }
        }
        assertEquals(BX * BZ, hierba, "no todas las columnas de la llanura tienen hierba ("
                + hierba + "/" + (BX * BZ) + ")");
    }

    @Test
    void elFondoDelAguaProfundoDaGrava() {
        Assumptions.assumeTrue(gpuAvailable(),
                "GPU OpenCL no disponible - el coral cae a CPU, test omitido");

        var prog = OrganelliumCoralReglas.compilar(reglas, paleta, MIN_GEN_Y, GEN_DEPTH);
        // El suelo a y=40 con 23 bloques de agua encima: la rama del suelo marino PROFUNDO
        // (a menos de 6 bloques de la superficie del agua vanilla da tierra: es la rama de la
        // orilla, y esa se midio tambien: ver el comentario del final).
        var t = tablas(prog.ruidosPorColumna(), 0);
        byte[] out = base();
        for (int z = 0; z < BZ; z++) {
            for (int x = 0; x < BX; x++) {
                for (int y = 41; y <= CORONA_MUNDO; y++) {
                    out[idx(x, y - Y0, z)] = (byte) AGUA;
                }
            }
        }
        int[] c = corona();
        OrganelliumCoralReglas.aplicar(OrganelliumGpuDevice.get(), prog, t, out, c,
                BX, BY, BZ, 0, Y0, 0, ROCA, AGUA, LAVA, AIRE);

        int grava = 0;
        for (int z = 0; z < BZ; z++) {
            for (int x = 0; x < BX; x++) {
                if (out[idx(x, 40 - Y0, z)] == GRAVA) {
                    grava++;
                }
            }
        }
        System.out.println("[ReglasTest] fondo de agua: grava=" + grava + "/" + (BX * BZ));
        assertTrue(grava == BX * BZ, "el fondo del agua deberia ser grava en toda la region ("
                + grava + "/" + (BX * BZ) + "): la rama del suelo marino del arbol no se aplico (o_O)");
    }

    private static int idx(int x, int y, int z) {
        return x + BX * (y + BY * z);
    }

    /**
     * [DELTA] La factoria posicional para la referencia de CPU (vanilla: la del {@code RandomState}
     * sembrado + el hash del nombre). En esta region NINGUNA condicion de gradiente llega a
     * sortear (el suelo de bedrock corta con Y), pero se pasa la de verdad por si acaso.
     */
    private static net.minecraft.world.level.levelgen.PositionalRandomFactory fabrica(
            net.minecraft.resources.ResourceLocation nombre) {
        return new net.minecraft.world.level.levelgen.LegacyRandomSource(1024L)
                .forkPositional().fromHashOf(nombre.toString()).forkPositional();
    }
}
