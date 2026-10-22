package team.visceral.organellium.gpu;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumGpuRinon;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * [DELTA] C5 PUERTA: <b>LA ESCRITURA</b> (el cuadro de la celda y su volcado a la seccion).
 *
 * <p>QUE SE PRUEBA: que la composicion (la monda + el riÃ±on =&gt; un id de paleta) y el volcado
 * (un id por bloque -&gt; el bloque REAL de la seccion) no pierden ni cambian nada: se lee de
 * vuelta la seccion con {@code getBlockState} y se compara bloque por bloque con el cuadro.
 *
 * <p>Y se prueba lo que hace que esto sea barato: la paleta es <b>una sola lista</b> (los estados
 * se reusan: 4 estados para 4.096 bloques) y el volcado entra por la SECCION (sin mundo, sin luz,
 * sin vecinos), con las posiciones de fluido devueltas para el post-proceso de vanilla.
 */
class EscrituraTest {

    private static OrganelliumCoralEscritura.Paleta paleta;
    private static int idAire;
    private static int idRoca;
    private static int idAgua;
    private static int idLava;
    private static int idHierba;

    @BeforeAll
    static void preparar() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
        paleta = new OrganelliumCoralEscritura.Paleta();
        idAire = paleta.id(Blocks.AIR.defaultBlockState());
        idRoca = paleta.id(Blocks.STONE.defaultBlockState());
        idAgua = paleta.id(Blocks.WATER.defaultBlockState());
        idLava = paleta.id(Blocks.LAVA.defaultBlockState());
        idHierba = paleta.id(Blocks.GRASS_BLOCK.defaultBlockState());
    }

    @Test
    void laComposicionJuntaLaMondaYElRinon() {
        byte[] roca = {1, 0, 0, 1, 0};
        byte[] fluido = {0, OrganelliumGpuRinon.AGUA, OrganelliumGpuRinon.LAVA, OrganelliumGpuRinon.AGUA, OrganelliumGpuRinon.AIRE};
        byte[] ids = OrganelliumCoralEscritura.componer(roca, fluido, idAire, idRoca, idAgua, idLava);
        assertEquals(idRoca, ids[0] & 0xFF, "donde la monda dice roca manda la roca");
        assertEquals(idAgua, ids[1] & 0xFF, "donde no hay roca y el riÃ±on dice agua, agua");
        assertEquals(idLava, ids[2] & 0xFF, "la lava del riÃ±on tiene que salir como lava");
        assertEquals(idRoca, ids[3] & 0xFF, "la roca le gana al fluido (la monda manda)");
        assertEquals(idAire, ids[4] & 0xFF, "sin roca y sin fluido: aire");
    }

    @Test
    void elVolcadoDejaLosBloquesEnLaSeccion() {
        var contenedor = new net.minecraft.world.level.chunk.PalettedContainer<>(
                net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY,
                Blocks.AIR.defaultBlockState(),
                net.minecraft.world.level.chunk.PalettedContainer.Strategy.SECTION_STATES);
        int startY = 32;
        byte[] roca = new byte[16 * 16 * 16];
        byte[] fluido = new byte[16 * 16 * 16];
        // Una columna "de terreno": roca hasta y=40 (local 8), agua hasta y=44, aire arriba.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    int i = x + 16 * (y + 16 * z);
                    if (y < 8) {
                        roca[i] = 1;
                    } else if (y < 12) {
                        fluido[i] = OrganelliumGpuRinon.AGUA;
                    }
                }
            }
        }
        byte[] ids = OrganelliumCoralEscritura.componer(roca, fluido, idAire, idRoca, idAgua, idLava);
        // La piel de la superficie: la hierba la pondria la GPU de reglas; aqui se prueba el
        // transporte, asi que se marca la capa superior de roca a mano.
        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                ids[x + 16 * (7 + 16 * z)] = (byte) idHierba;
            }
        }
        var cuadro = new OrganelliumCoralEscritura.Cuadro(0, startY, 0, 16, 16, 16, paleta, ids);

        List<BlockPos> fluidos = new ArrayList<>();
        int escritos = OrganelliumCoralEscritura.enContenedor(cuadro, contenedor, 0, startY, 0, fluidos);
        assertEquals(16 * 16 * 16, escritos, "se tienen que escribir los 4.096 bloques");

        for (int z = 0; z < 16; z++) {
            for (int x = 0; x < 16; x++) {
                for (int y = 0; y < 16; y++) {
                    BlockState esperado = cuadro.en(x, y, z);
                    BlockState real = contenedor.get(x, y, z);
                    assertSame(esperado, real, "el bloque (" + x + "," + y + "," + z
                            + ") no es el del cuadro");
                }
            }
        }
        // La piel: hierba arriba de la roca (y=7 local) y aire por encima del agua.
        assertSame(Blocks.GRASS_BLOCK.defaultBlockState(), contenedor.get(0, 7, 0),
                "la hierba tiene que estar donde la puso el cuadro");
        assertSame(Blocks.WATER.defaultBlockState(), contenedor.get(0, 8, 0),
                "el agua empieza donde la puso el cuadro");
        assertSame(Blocks.AIR.defaultBlockState(), contenedor.get(0, 12, 0),
                "por encima del agua va el aire");

        // Las posiciones de fluido: 16x16 columnas x 4 bloques de agua.
        assertEquals(16 * 16 * 4, fluidos.size(),
                "el volcado tiene que devolver las posiciones con fluido (para el post-proceso)");
        assertEquals(new BlockPos(0, startY + 8, 0), fluidos.get(0),
                "la primera posicion con fluido es la del primer bloque de agua");
    }

    @Test
    void laPaletaReusaLosEstados() {
        var p = new OrganelliumCoralEscritura.Paleta();
        int a = p.id(Blocks.STONE.defaultBlockState());
        int b = p.id(Blocks.STONE.defaultBlockState());
        assertEquals(a, b, "el mismo estado tiene que dar el mismo id (una sola lista)");
        assertEquals(1, p.tamano(), "un solo estado en la paleta");
        assertTrue(p.buscar(Blocks.GRAVEL.defaultBlockState()) < 0,
                "un estado que no esta no tiene id (-1)");
    }
}
