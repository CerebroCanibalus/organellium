// [DELTA] (2026-10-31) - Module: neoforge
//
// EL GATE DEL ESCRITOR DE ARBOLES (A5).
//
// POR QUE EXISTE: `ArbolesAlmacen.escribir` traduce una lista de bloques SUELTOS (posicion de mundo
// empaquetada en un long + marcador 1=tronco) a voxels de una `LodSeccion` (posicion LOCAL 0..31).
// Esa traduccion tiene las tres trampas de siempre en este proyecto, y ninguna se ve en una
// captura:
//   1. `x >> 5` para el indice de seccion y `x & 31` para el local: con coordenadas NEGATIVAS el
//      desplazamiento y la mascara tienen que ser los mismos que usa el resto del almacen.
//   2. El marcador: 1 es TRONCO y CUALQUIER otro valor es HOJA (el kernel escribe 2, pero la regla
//      es "1 = tronco").
//   3. El id del bloque va por `PaletaLod` (registro + 1, aire = 0): escribir el id del registro a
//      pelo desplaza TODOS los bloques una posicion y el bosque sale de piedra.
//
// Y OJO CON EL REGISTRO Y CON `Blocks` (landmine 46): en un test JUnit hay que arrancar vanilla
// (`TestBootstrap.vanilla()`) y poblar `Block.BLOCK_STATE_REGISTRY`, o `PaletaLod.id` revienta. Por
// eso los estados NO son `static final`: se piden DENTRO de cada test, despues del bootstrap.
package team.visceral.organellium.worldgen.features;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.util.List;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;

import team.visceral.organellium.worldgen.almacen.Almacen;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

class ArbolesAlmacenTest {

    /** [DELTA] (2026-10-31) LANDMINE 46: arranque de vanilla + el registro de blockstates. (x_x) */
    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static BlockState tronco() {
        return Blocks.OAK_LOG.defaultBlockState();
    }

    private static BlockState hoja() {
        return Blocks.OAK_LEAVES.defaultBlockState();
    }

    private static ArbolGenerador.Bloque bloque(int x, int y, int z, int marcador) {
        return new ArbolGenerador.Bloque(ArbolGenerador.empaquetar(x, y, z), marcador);
    }

    /**
     * [DELTA] (2026-10-31) EL TRONCO Y LA HOJA CAEN EN SU VOXEL, con el id de la PALETA.
     *
     * <p>Si el escritor usara el id del registro sin el desfase de `PaletaLod`, el tronco se leeria
     * como la hoja (o como otro bloque cualquiera) sin un solo error. (o_O)</p>
     */
    @Test
    void elTroncoYLaHojaCaenEnSuVoxelConElIdDeLaPaleta() {
        Almacen almacen = new Almacen(64L * 1024L * 1024L);

        int x = 40;
        int y = 70;
        int z = 56;

        List<ArbolGenerador.Bloque> bloques = List.of(
                bloque(x, y, z, 1),          // tronco
                bloque(x, y + 3, z, 2));     // hoja

        assertEquals(2, ArbolesAlmacen.escribir(almacen, bloques, tronco(), hoja()));

        LodSeccion seccion = almacen.siExiste(0, x >> 5, y >> 5, z >> 5);
        assertNotNull(seccion, "la seccion del tronco tiene que existir");

        assertEquals(PaletaLod.id(tronco()),
                Voxel.bloque(seccion.obtener(x & 31, y & 31, z & 31)), "el marcador 1 es TRONCO");
        assertEquals(PaletaLod.id(hoja()),
                Voxel.bloque(seccion.obtener(x & 31, (y + 3) & 31, z & 31)), "el resto es HOJA");
    }

    /**
     * [DELTA] (2026-10-31) COORDENADAS NEGATIVAS: seccion y local, sin transponer.
     *
     * <p>Con `x = -1` la seccion es la -1 y el local es el 31. Si el escritor usara `% 32` en vez de
     * `& 31` el local saldria -1 (fuera del array); si usara `/ 32` en vez de `>> 5` la seccion
     * saldria 0 (el bloque apareceria 32 bloques al lado). (x_x)</p>
     */
    @Test
    void lasCoordenadasNegativasCaenEnSuSeccionYSuLocal() {
        Almacen almacen = new Almacen(64L * 1024L * 1024L);

        int x = -1;
        int y = -2;
        int z = -33;

        assertEquals(1, ArbolesAlmacen.escribir(almacen,
                List.of(bloque(x, y, z, 1)), tronco(), hoja()));

        LodSeccion seccion = almacen.siExiste(0, x >> 5, y >> 5, z >> 5);
        assertNotNull(seccion, "la seccion (-1,-1,-2) tiene que existir");
        assertEquals(-1, seccion.sx(), "x = -1 es la seccion -1, no la 0");
        assertEquals(-2, seccion.sz(), "z = -33 es la seccion -2, no la 0");
        assertEquals(PaletaLod.id(tronco()),
                Voxel.bloque(seccion.obtener(31, 30, 31)), "el local es 31/30/31, no negativo");
    }

    /**
     * [DELTA] (2026-10-31) UN `BlockState` NULO NO SE ESCRIBE (y no se cuenta).
     *
     * <p>La decision puede llegar sin tronco o sin hoja (el proveedor del `TreeConfiguration` fallo).
     * Escribir un nulo seria un NPE dentro del hilo escritor del deposito, o sea una celda perdida
     * por un arbol. (x_x)</p>
     */
    @Test
    void unEstadoNuloNoSeEscribeNiSeCuenta() {
        Almacen almacen = new Almacen(64L * 1024L * 1024L);

        assertEquals(0, ArbolesAlmacen.escribir(almacen,
                List.of(bloque(8, 70, 8, 1), bloque(8, 71, 8, 2)), null, null));
    }
}
