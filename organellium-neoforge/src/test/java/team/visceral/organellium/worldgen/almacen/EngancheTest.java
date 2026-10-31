// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL ENGANCHE (GOSPLAN A2): lo que el kombinat publica acaba en el almacen, y sale
// IGUAL de lo que entro.
//
// Es la puerta de la fase: `difs == 0`. Un enganche que escribe "casi todo" no sirve, porque el
// fallo no se ve: el almacen se llena de terreno plausible y el LOD (A3) dibuja un mundo que no es.
// Por eso el test compara bloque a bloque el cuadro de entrada contra lo que devuelve el Extractor
// pasando por el almacen. (o_O)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.PalettedContainer;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

class EngancheTest {

    /** Que lleva el cuadro sintetico. (o_-) */
    private enum Contenido { MIXTO, AIRE, PIEDRA }

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static PalettedContainer<BlockState> contenedor() {
        return new PalettedContainer<>(Block.BLOCK_STATE_REGISTRY, Blocks.AIR.defaultBlockState(),
                PalettedContainer.Strategy.SECTION_STATES);
    }

    /** Un cuadro de 16^3 bloques (una seccion de chunk), como los que produce el kombinat. (o_-) */
    private static OrganelliumCoralEscritura.Cuadro cuadro(int startX, int startY, int startZ,
                                                           Contenido contenido) {
        OrganelliumCoralEscritura.Paleta paleta = new OrganelliumCoralEscritura.Paleta();
        int aire = paleta.id(Blocks.AIR.defaultBlockState());
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());
        int tierra = paleta.id(Blocks.DIRT.defaultBlockState());

        int lado = 16;
        byte[] ids = new byte[lado * lado * lado];
        for (int z = 0; z < lado; z++) {
            for (int y = 0; y < lado; y++) {
                for (int x = 0; x < lado; x++) {
                    int v;
                    switch (contenido) {
                        case AIRE -> v = aire;
                        case PIEDRA -> v = piedra;
                        default -> v = y < 8 ? piedra : (((x + z) & 1) == 0 ? tierra : aire);
                    }
                    ids[x + lado * (y + lado * z)] = (byte) v;
                }
            }
        }
        return new OrganelliumCoralEscritura.Cuadro(startX, startY, startZ,
                lado, lado, lado, paleta, ids);
    }

    /**
     * La puerta de A2: cuadro -> almacen -> seccion, bloque a bloque. (o_O)
     */
    @Test
    void elCuadroLlegaAlAlmacenIgual() {
        OrganelliumCoralEscritura.Cuadro c = cuadro(0, 0, 0, Contenido.MIXTO);
        Almacen almacen = new Almacen(64L << 20);

        Voxelizador.volcar(almacen, c);

        assertEquals(1, almacen.secciones(), "un cuadro de 16^3 toca UNA seccion de 32^3");

        PalettedContainer<BlockState> destino = contenedor();
        Extractor.extraer(almacen.seccion(0, 0, 0, 0), 0, 0, 0, destino);

        int difs = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    if (!c.en(x, y, z).equals(destino.get(x, y, z))) {
                        difs++;
                    }
                }
            }
        }
        assertEquals(0, difs, "bloques que no coinciden (la puerta de A2)");
    }

    /** Aire: NO se crea la seccion (ausente = aire, y son 256 KB por nada). (o_-) */
    @Test
    void elAireNoCreaSecciones() {
        Almacen almacen = new Almacen(64L << 20);

        Voxelizador.volcar(almacen, cuadro(0, 0, 0, Contenido.AIRE));

        assertEquals(0, almacen.secciones(), "una celda de aire no debe ocupar nada");
    }

    /**
     * El cuadro desplazado (y en NEGATIVO) cae en SU seccion, no en el origen. Es el landmine del
     * `>>` contra la division: `-1 / 32 == 0` pero `-1 >> 5 == -1`. (x_x)
     */
    @Test
    void elCuadroDesplazadoCaeEnSuSeccion() {
        Almacen almacen = new Almacen(64L << 20);

        Voxelizador.volcar(almacen, cuadro(100, 200, -50, Contenido.PIEDRA));

        assertEquals(1, almacen.secciones(), "solo una seccion");
        assertNull(almacen.siExiste(0, 0, 0, 0), "no debe caer en el origen");

        LodSeccion s = almacen.siExiste(0, 100 >> 5, 200 >> 5, -50 >> 5);
        assertNotNull(s, "seccion del cuadro desplazado");

        int esperado = PaletaLod.id(Blocks.STONE.defaultBlockState());
        assertEquals(esperado, Voxel.bloque(s.obtener(100 & 31, 200 & 31, -50 & 31)),
                "el bloque (0,0,0) del cuadro es el (100,200,-50) del mundo");
    }

    /**
     * El hilo del deposito: publicar es O(1) y el volcado llega despues. Si esto no pasa, el
     * enganche esta encolando en un sitio donde nadie escucha. (o_-)
     */
    @Test
    void loPublicadoLlegaPorElHilo() throws InterruptedException {
        long antes = Deposito.escritas();

        Deposito.publicar(cuadro(512, 64, 512, Contenido.PIEDRA));

        long limite = System.nanoTime() + 10_000_000_000L;
        while (Deposito.escritas() == antes && System.nanoTime() < limite) {
            Thread.sleep(5L);
        }

        assertEquals(antes + 1, Deposito.escritas(), "el hilo no volco la celda");
        assertEquals(0, Deposito.fallos(), "el volcado no debe fallar");

        Almacen a = Deposito.ver();
        assertNotNull(a, "el almacen debe existir tras escribir");
        assertNotNull(a.siExiste(0, 512 >> 5, 64 >> 5, 512 >> 5), "la seccion no esta");
    }
}
