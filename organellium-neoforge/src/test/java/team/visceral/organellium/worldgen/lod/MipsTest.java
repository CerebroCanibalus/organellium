// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DE LA CADENA DE MIPS.
//
// Es la pieza que hace posible A3: sin niveles gruesos el nivel 0 no cabe en memoria (12,58 MB por
// celda). Y es donde se falla por geometria, no por logica: un voxel del padre resume 2x2x2 voxels
// de los hijos, y si el mapeo se desplaza el mundo se ve "casi bien" pero con el terreno corrido
// media celda. Por eso el test incluye una prueba de TRANSPOSICION con un bloque unico. (x_x)
package team.visceral.organellium.worldgen.lod;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.almacen.Almacen;

class MipsTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    private static Almacen almacen() {
        // 9 secciones de 256 KB = 2,25 MB; 64 MB sobra. (o_-)
        return new Almacen(64L << 20);
    }

    private static long voxel(BlockState estado) {
        return Voxel.de(PaletaLod.id(estado), 0, 0);
    }

    private static void llenar(Almacen a, int sx, int sy, int sz, BlockState estado) {
        LodSeccion s = a.seccion(0, sx, sy, sz);
        long v = voxel(estado);
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    s.poner(x, y, z, v);
                }
            }
        }
    }

    /** Ocho secciones de piedra dan una de piedra. Y devuelve 8 (los ocho estaban). (o_-) */
    @Test
    void ochoHijosDePiedraDanUnaDePiedra() {
        Almacen a = almacen();
        for (int dx = 0; dx < 2; dx++) {
            for (int dy = 0; dy < 2; dy++) {
                for (int dz = 0; dz < 2; dz++) {
                    llenar(a, dx, dy, dz, Blocks.STONE.defaultBlockState());
                }
            }
        }

        LodSeccion destino = new LodSeccion(1, 0, 0, 0);
        assertEquals(8, Mips.reducir(a, destino), "los ocho hijos existen");
        assertEquals(LodSeccion.VOLUMEN, destino.noAire(), "la seccion entera es piedra");
    }

    /** Un hijo que falta es aire: no se inventa terreno. (o_-) */
    @Test
    void elHijoQueFaltaEsAire() {
        Almacen a = almacen();
        LodSeccion hijo = a.seccion(0, 0, 0, 0);
        hijo.poner(0, 0, 0, voxel(Blocks.STONE.defaultBlockState()));

        LodSeccion destino = new LodSeccion(1, 0, 0, 0);
        assertEquals(1, Mips.reducir(a, destino), "solo un hijo existe");
        assertEquals(PaletaLod.id(Blocks.STONE.defaultBlockState()),
                Voxel.bloque(destino.obtener(0, 0, 0)), "el bloque del unico hijo");
        assertEquals(Voxel.AIRE, destino.obtener(1, 0, 0), "lo que no estaba es aire");
    }

    /**
     * TRANSPOSICION: el voxel (31,31,31) del hijo (1,1,1) cae en el (31,31,31) del padre, y en
     * ninguno mas. Es el fallo clasico del mip: el mundo se ve bien pero corrido. (x_x)
     *
     * <p>OJO, AQUI SE FALLO EL 30-10: la primera version de este test pedia el (15,15,15) y estaba
     * mal. El padre cubre el DOBLE de bloques, asi que sus 32 voxels necesitan 64 voxels de hijo: los
     * 16 primeros voxels del padre salen del hijo de offset 0 y los 16 ultimos del offset 1. El voxel
     * 31 del hijo 1 es el 31 del padre, no el 15. (o_O)</p>
     */
    @Test
    void laGeometriaNoSeDesplaza() {
        Almacen a = almacen();
        LodSeccion hijo = a.seccion(0, 1, 1, 1);
        hijo.poner(31, 31, 31, voxel(Blocks.GOLD_BLOCK.defaultBlockState()));

        LodSeccion destino = new LodSeccion(1, 0, 0, 0);
        Mips.reducir(a, destino);

        int oro = PaletaLod.id(Blocks.GOLD_BLOCK.defaultBlockState());
        assertEquals(oro, Voxel.bloque(destino.obtener(31, 31, 31)), "el voxel 31 -> el 31");
        assertEquals(Voxel.AIRE, destino.obtener(30, 31, 31), "el vecino de abajo no lo recibe");
        assertEquals(1, destino.noAire(), "UN solo voxel con bloque en todo el padre");
    }

    /**
     * EL HUECO QUE DEJO EL TEST ANTERIOR: el hijo se elige por los bits ALTOS del voxel del padre
     * (16 voxels de padre por hijo). Un bloque en el (0,0,0) del hijo (1,0,0) tiene que salir en el
     * (16,0,0) del padre. Si el implementador liga el hijo a `dx`/`dy`/`dz` (lo natural si lee "de
     * los ocho hijos"), el bloque aparece en el (0,0,0) y este test lo caza. (o_O)
     */
    @Test
    void elHijoSeEligePorLosBitsAltos() {
        Almacen a = almacen();
        LodSeccion hijo = a.seccion(0, 1, 0, 0);
        hijo.poner(0, 0, 0, voxel(Blocks.GOLD_BLOCK.defaultBlockState()));

        LodSeccion destino = new LodSeccion(1, 0, 0, 0);
        Mips.reducir(a, destino);

        int oro = PaletaLod.id(Blocks.GOLD_BLOCK.defaultBlockState());
        assertEquals(oro, Voxel.bloque(destino.obtener(16, 0, 0)),
                "el hijo +X empieza en el voxel 16");
        assertEquals(Voxel.AIRE, destino.obtener(0, 0, 0), "el origen NO lo recibe");
        assertEquals(1, destino.noAire(), "UN solo voxel con bloque");
    }

    /** Opaco gana a no-opaco: la piedra del lado tapa el agua. (⌒‿⌒) */
    @Test
    void elOpacoGanaAlNoOpaco() {
        Almacen a = almacen();
        LodSeccion hijo = a.seccion(0, 0, 0, 0);
        hijo.poner(0, 0, 0, voxel(Blocks.WATER.defaultBlockState()));
        hijo.poner(1, 0, 0, voxel(Blocks.STONE.defaultBlockState()));

        LodSeccion destino = new LodSeccion(1, 0, 0, 0);
        Mips.reducir(a, destino);

        assertEquals(PaletaLod.id(Blocks.STONE.defaultBlockState()),
                Voxel.bloque(destino.obtener(0, 0, 0)), "la piedra (opaca) gana al agua");
    }

    /**
     * Dos no-opacos y no-aire: gana el id MAYOR (el orden del registro, no un capricho). El test
     * compara contra `Math.max` de los dos ids, no contra un numero fijo: los ids del registro
     * cambian con los mods y el contrato es la REGLA, no el valor. (o_-)
     */
    @Test
    void entreDosNoOpacosGanaElIdMayor() {
        Almacen a = almacen();
        LodSeccion hijo = a.seccion(0, 0, 0, 0);
        hijo.poner(0, 0, 0, voxel(Blocks.GLASS.defaultBlockState()));
        hijo.poner(1, 0, 0, voxel(Blocks.WATER.defaultBlockState()));

        LodSeccion destino = new LodSeccion(1, 0, 0, 0);
        Mips.reducir(a, destino);

        int vidrio = PaletaLod.id(Blocks.GLASS.defaultBlockState());
        int agua = PaletaLod.id(Blocks.WATER.defaultBlockState());
        assertEquals(Math.max(vidrio, agua), Voxel.bloque(destino.obtener(0, 0, 0)),
                "gana el id mayor (ninguno es opaco)");
    }

    /** Dos pasadas dan lo mismo: el mip es determinista. (o_-) */
    @Test
    void esDeterminista() {
        Almacen a = almacen();
        LodSeccion hijo = a.seccion(0, 0, 0, 0);
        for (int i = 0; i < LodSeccion.LADO; i++) {
            hijo.poner(i, i, i, voxel(Blocks.DIRT.defaultBlockState()));
        }

        LodSeccion uno = new LodSeccion(1, 0, 0, 0);
        LodSeccion dos = new LodSeccion(1, 0, 0, 0);
        Mips.reducir(a, uno);
        Mips.reducir(a, dos);

        int difs = 0;
        for (int y = 0; y < LodSeccion.LADO; y++) {
            for (int z = 0; z < LodSeccion.LADO; z++) {
                for (int x = 0; x < LodSeccion.LADO; x++) {
                    if (uno.obtener(x, y, z) != dos.obtener(x, y, z)) {
                        difs++;
                    }
                }
            }
        }
        assertEquals(0, difs, "dos pasadas, el mismo resultado");
    }
}
