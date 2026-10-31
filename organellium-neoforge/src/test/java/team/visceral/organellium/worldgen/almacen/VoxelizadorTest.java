// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DEL VOXELIZADOR: del `Cuadro` al almacen, sin transponer y con las DOS representaciones.
//
// El fallo que evita, y es el peor posible: un voxelizador que solo entiende `ids` pasa los tests
// sinteticos y **no funciona en el juego**, porque el pipeline residente manda `Empaquetado` e `ids`
// es `null`. Por eso el test construye EL MISMO terreno de las dos formas y exige que el almacen
// salga IDENTICO. (o_O)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Empaquetado;
import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura.Paleta;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.PaletaLod;
import team.visceral.organellium.worldgen.lod.Voxel;

class VoxelizadorTest {

    private static final long PRESUPUESTO = 10_000L * LodSeccion.BYTES_VACIA;
    private static final int BX = 64;
    private static final int BY = 32;
    private static final int BZ = 64;

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** NADA de estaticos que toquen `Blocks`: el `<clinit>` corre antes del `@BeforeAll`. (x_x) */
    private static BlockState[] cinco() {
        return new BlockState[] {
            Blocks.AIR.defaultBlockState(),
            Blocks.STONE.defaultBlockState(),
            Blocks.DIRT.defaultBlockState(),
            Blocks.SAND.defaultBlockState(),
            Blocks.DEEPSLATE.defaultBlockState(),
        };
    }

    /** El patron: funcion pura de la coordenada local, para poder recalcularlo al verificar. (o_-) */
    private static int patron(int lx, int ly, int lz) {
        return ((lx >> 3) + (ly >> 3) + (lz >> 3)) % 5;
    }

    private static byte[] idsDelPatron(Paleta paleta) {
        byte[] ids = new byte[BX * BY * BZ];
        BlockState[] est = cinco();
        for (int lz = 0; lz < BZ; lz++) {
            for (int ly = 0; ly < BY; ly++) {
                for (int lx = 0; lx < BX; lx++) {
                    ids[lx + BX * (ly + BY * lz)] = (byte) paleta.id(est[patron(lx, ly, lz)]);
                }
            }
        }
        return ids;
    }

    /** Construye el `Empaquetado` a mano: el test es el que define la codificacion. (o_-) */
    private static Empaquetado empaquetar(byte[] ids, int paletaTamano) {
        int secX = BX >> 4;
        int secY = BY >> 4;
        int secZ = BZ >> 4;
        int total = secX * secY * secZ;
        int bits = OrganelliumCoralEscritura.bitsDe(paletaTamano);
        int vpl = 64 / bits;
        int lps = (4096 + vpl - 1) / vpl;
        long[] longs = new long[total * lps];
        int[] uniforme = new int[total];
        int[] ceros = new int[total];

        for (int cz = 0; cz < secZ; cz++) {
            for (int cx = 0; cx < secX; cx++) {
                for (int sy = 0; sy < secY; sy++) {
                    int sec = ((cz * secX + cx) * secY + sy);
                    int primero = -1;
                    boolean uni = true;

                    for (int y = 0; y < 16; y++) {
                        for (int z = 0; z < 16; z++) {
                            for (int x = 0; x < 16; x++) {
                                int lx = cx * 16 + x;
                                int ly = sy * 16 + y;
                                int lz = cz * 16 + z;
                                int id = ids[lx + BX * (ly + BY * lz)] & 0xFF;
                                if (primero < 0) {
                                    primero = id;
                                } else if (id != primero) {
                                    uni = false;
                                }
                                int bi = (y << 8) | (z << 4) | x;
                                longs[sec * lps + bi / vpl] |= ((long) id) << ((bi % vpl) * bits);
                            }
                        }
                    }

                    uniforme[sec] = uni ? primero : -1;
                }
            }
        }

        return new Empaquetado(secX, secY, secZ, bits, lps, longs, uniforme, ceros, ceros, ceros, ceros);
    }

    /** Las dos representaciones del MISMO terreno tienen que dar el MISMO almacen. (o_O) */
    @Test
    void lasDosRepresentacionesDanElMismoAlmacen() {
        Paleta paleta = new Paleta();
        byte[] ids = idsDelPatron(paleta);

        OrganelliumCoralEscritura.Cuadro conIds = new OrganelliumCoralEscritura.Cuadro(
                0, 0, 0, BX, BY, BZ, paleta, ids, null);
        OrganelliumCoralEscritura.Cuadro empaquetado = new OrganelliumCoralEscritura.Cuadro(
                0, 0, 0, BX, BY, BZ, paleta, null, empaquetar(ids, paleta.tamano()));

        Almacen a = new Almacen(PRESUPUESTO);
        Almacen b = new Almacen(PRESUPUESTO);
        Voxelizador.volcar(a, conIds);
        Voxelizador.volcar(b, empaquetado);

        assertEquals(a.secciones(), b.secciones(), "distinto numero de secciones");

        for (int sz = 0; sz < 2; sz++) {
            for (int sx = 0; sx < 2; sx++) {
                LodSeccion sa = a.siExiste(0, sx, 0, sz);
                LodSeccion sb = b.siExiste(0, sx, 0, sz);
                assertNotNull(sa, "falta la seccion (" + sx + ",0," + sz + ") en ids");
                assertNotNull(sb, "falta la seccion (" + sx + ",0," + sz + ") en empaquetado");

                for (int y = 0; y < LodSeccion.LADO; y++) {
                    for (int z = 0; z < LodSeccion.LADO; z++) {
                        for (int x = 0; x < LodSeccion.LADO; x++) {
                            assertEquals(Voxel.bloque(sa.obtener(x, y, z)),
                                    Voxel.bloque(sb.obtener(x, y, z)),
                                    "difieren en (" + x + "," + y + "," + z + ") de la seccion ("
                                            + sx + ",0," + sz + ")");
                        }
                    }
                }
            }
        }
    }

    /** El patron llega al voxel que toca: ni transpuesto ni desplazado. (x_x) */
    @Test
    void elPatronLlegaSinTransponer() {
        Paleta paleta = new Paleta();
        byte[] ids = idsDelPatron(paleta);
        OrganelliumCoralEscritura.Cuadro cuadro = new OrganelliumCoralEscritura.Cuadro(
                0, 0, 0, BX, BY, BZ, paleta, ids, null);

        Almacen a = new Almacen(PRESUPUESTO);
        Voxelizador.volcar(a, cuadro);

        BlockState[] est = cinco();

        for (int sz = 0; sz < 2; sz++) {
            for (int sx = 0; sx < 2; sx++) {
                LodSeccion s = a.siExiste(0, sx, 0, sz);
                assertNotNull(s, "falta la seccion (" + sx + ",0," + sz + ")");

                for (int y = 0; y < LodSeccion.LADO; y++) {
                    for (int z = 0; z < LodSeccion.LADO; z++) {
                        for (int x = 0; x < LodSeccion.LADO; x++) {
                            int lx = sx * LodSeccion.LADO + x;
                            int lz = sz * LodSeccion.LADO + z;
                            int esperado = PaletaLod.id(est[patron(lx, y, lz)]);
                            assertEquals(esperado, Voxel.bloque(s.obtener(x, y, z)),
                                    "voxel (" + x + "," + y + "," + z + ") de la seccion ("
                                            + sx + ",0," + sz + ")");
                        }
                    }
                }
            }
        }
    }

    /** Un cuadro con el origen en negativo tiene que caer en las secciones negativas. (o_O) */
    @Test
    void elOrigenNegativoCaeDondeToca() {
        Paleta paleta = new Paleta();
        byte[] ids = idsDelPatron(paleta);
        OrganelliumCoralEscritura.Cuadro cuadro = new OrganelliumCoralEscritura.Cuadro(
                -64, 0, -64, BX, BY, BZ, paleta, ids, null);

        Almacen a = new Almacen(PRESUPUESTO);
        Voxelizador.volcar(a, cuadro);

        // 64 bloques con origen -64 => secciones sx = -2 y -1, sz = -2 y -1.
        for (int sz = -2; sz <= -1; sz++) {
            for (int sx = -2; sx <= -1; sx++) {
                assertNotNull(a.siExiste(0, sx, 0, sz),
                        "falta la seccion (" + sx + ",0," + sz + ")");
            }
        }
        assertNull(a.siExiste(0, 0, 0, 0), "no debe crear la seccion del origen 0");
    }

    /** Una seccion entera de aire no se crea: ausente = aire y 256 KB menos. (o_-) */
    @Test
    void unaSeccionDeAireNoSeCrea() {
        Paleta paleta = new Paleta();
        byte[] ids = new byte[BX * BY * BZ];
        int aire = paleta.id(Blocks.AIR.defaultBlockState());
        for (int i = 0; i < ids.length; i++) {
            ids[i] = (byte) aire;
        }

        // Solo la mitad de abajo del cuadro lleva piedra; la de arriba queda de aire.
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());
        for (int lz = 0; lz < BZ; lz++) {
            for (int ly = 0; ly < 16; ly++) {
                for (int lx = 0; lx < BX; lx++) {
                    ids[lx + BX * (ly + BY * lz)] = (byte) piedra;
                }
            }
        }

        OrganelliumCoralEscritura.Cuadro cuadro = new OrganelliumCoralEscritura.Cuadro(
                0, 0, 0, BX, BY, BZ, paleta, ids, null);

        Almacen a = new Almacen(PRESUPUESTO);
        Voxelizador.volcar(a, cuadro);

        assertNotNull(a.siExiste(0, 0, 0, 0), "la seccion de piedra debe existir");
        assertNull(a.siExiste(0, 0, 1, 0), "la seccion de aire no debe crearse");
    }
}
