// [DELTA] (2026-10-30) - Module: neoforge
//
// EL CONTRATO DE LA LUZ DE CIELO EN EL VOXEL.
//
// POR QUE: hoy el voxelizador escribe `Voxel.de(id, 0, 0)` — luz CERO en todos los voxels. El LOD
// sombrea con la luz del voxel, asi que sin esto todo el terreno lejano sale plano y negro. La
// propagacion de verdad es A6; esto es el barrido por columna que el plan pide para A2. (o_-)
//
// LA REGLA, y el detalle que la hace util: un voxel esta a la LUZ DEL CIELO si no hay ningun bloque
// que TAPE por encima de el en su columna (`canOcclude()`), no "si es el mas alto de la columna".
// Con la version ingenua (el mas alto), una piedra debajo de unas hojas se queda a oscuras; con esta,
// las hojas no tapan y la piedra se ve iluminada. Medido: hojas, agua y vidrio dan canOcclude=false.
// (⌒‿⌒)
package team.visceral.organellium.worldgen.almacen;

import static org.junit.jupiter.api.Assertions.assertEquals;

import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import team.visceral.organellium.worldgen.gpu.OrganelliumCoralEscritura;
import team.visceral.organellium.worldgen.lod.LodSeccion;
import team.visceral.organellium.worldgen.lod.Voxel;

class VoxelizadorLuzTest {

    @BeforeAll
    static void arrancarVanilla() {
        team.visceral.organellium.support.TestBootstrap.vanilla();
    }

    /** Una columna de roca de y=0 a y=7; el resto aire. Devuelve el cuadro de 16^3. (o_-) */
    private static OrganelliumCoralEscritura.Cuadro columna(boolean hojasArriba) {
        OrganelliumCoralEscritura.Paleta paleta = new OrganelliumCoralEscritura.Paleta();
        int aire = paleta.id(Blocks.AIR.defaultBlockState());
        int piedra = paleta.id(Blocks.STONE.defaultBlockState());
        int hojas = paleta.id(Blocks.OAK_LEAVES.defaultBlockState());

        int lado = 16;
        byte[] ids = new byte[lado * lado * lado];
        for (int z = 0; z < lado; z++) {
            for (int y = 0; y < lado; y++) {
                for (int x = 0; x < lado; x++) {
                    int v = aire;
                    if (y < 8) {
                        v = piedra;
                    } else if (hojasArriba && y == 9 && x == 0 && z == 0) {
                        v = hojas;
                    }
                    ids[x + lado * (y + lado * z)] = (byte) v;
                }
            }
        }
        return new OrganelliumCoralEscritura.Cuadro(0, 0, 0, lado, lado, lado, paleta, ids);
    }

    private static LodSeccion volcar(boolean hojasArriba) {
        Almacen almacen = new Almacen(64L << 20);
        Voxelizador.volcar(almacen, columna(hojasArriba));
        return almacen.seccion(0, 0, 0, 0);
    }

    /** La roca de arriba ve el cielo; la de abajo no. (o_-) */
    @Test
    void elTechoVeElCieloYElInteriorNo() {
        LodSeccion s = volcar(false);

        assertEquals(15, Voxel.luzCielo(s.obtener(0, 7, 0)), "el bloque de arriba (y=7) ve el cielo");
        assertEquals(0, Voxel.luzCielo(s.obtener(0, 6, 0)), "el de debajo (y=6) esta tapado");
        assertEquals(0, Voxel.luzCielo(s.obtener(0, 0, 0)), "el fondo, a oscuras");
    }

    /**
     * LAS HOJAS NO TAPAN: `canOcclude()` es false para hojas, agua y vidrio. Una piedra con hojas
     * encima sigue viendo el cielo. Es lo que separa esta regla de "el bloque mas alto de la
     * columna", que la dejaria negra. (o_O)
     */
    @Test
    void lasHojasNoTapanElCielo() {
        LodSeccion s = volcar(true);

        assertEquals(15, Voxel.luzCielo(s.obtener(0, 7, 0)),
                "la piedra bajo las hojas sigue iluminada");
        assertEquals(15, Voxel.luzCielo(s.obtener(0, 9, 0)), "y la hoja tambien");
    }

    /** Una columna sin roca no escribe nada: el aire no llega al almacen. (o_-) */
    @Test
    void elAireNoSeEscribe() {
        LodSeccion s = volcar(false);

        assertEquals(0, Voxel.luzCielo(s.obtener(0, 12, 0)), "el aire de arriba no es un voxel");
        assertEquals(Voxel.AIRE, s.obtener(0, 12, 0), "es aire");
    }
}
