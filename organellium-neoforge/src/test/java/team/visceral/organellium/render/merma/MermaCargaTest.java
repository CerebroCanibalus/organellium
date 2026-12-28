// [DELTA] MERMA (2026-12-24) - Module: neoforge
//
// Gate del NIVEL INTERMEDIO y de la cobertura real por tesela:
//  - `Merma.pasoProvisional`: paso barato con el que se tapa una tesela sin malla mientras se
//    teje el de calidad (2->4, 4->8; los lejanos no tienen provisional).
//  - `MermaCercano.Mapa.teselaCompleta`: true si TODOS los chunks de la tesela estan cargados
//    en la foto. El gestor salta esas teselas (vanilla las cubre: sin solape) y dibuja las
//    incompletas en el lote sin fundido (tapan los huecos del anillo). (o_-)
package team.visceral.organellium.render.merma;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MermaCargaTest {

    @ParameterizedTest(name = "paso {0} -> provisional {1}")
    @CsvSource({
            "2, 4",
            "4, 8",
            "8, -1",
            "16, -1",
            "32, -1",
            "64, -1",
            "128, -1"
    })
    void soloLosPasosDeCalidadTienenProvisional(int paso, int esperado) {
        assertEquals(esperado, Merma.pasoProvisional(paso),
                "pasoProvisional(" + paso + ")"); // (o_-)
    }

    @ParameterizedTest(name = "falta({0},{1}) tesela({2},{3},{4}) -> {5}")
    @CsvSource({
            // mapa de 8x8 chunks (128x128 bl = 1 tesela): todo cargado => completa
            "-1, -1, 0, 0, 128, true",
            // falta el chunk (5,2) => la tesela entera (0,0,128) NO esta completa
            "5, 2, 0, 0, 128, false",
            // la sub-tesela (16,16,64) = chunks 1..4 x 1..4 no toca (5,2) => completa
            "5, 2, 16, 16, 64, true",
            // falta el chunk (1,1) => la sub-tesela (16,16,64) (chunks 1..4) queda incompleta
            "1, 1, 16, 16, 64, false",
            // falta la esquina (7,7) => la tesela entera incompleta
            "7, 7, 0, 0, 128, false",
            // falta el chunk (0,0) => la sub-tesela (16,16,64) no lo toca => completa
            "0, 0, 16, 16, 64, true"
    })
    void laTeselaEstaCompletaSoloSiTodosSusChunksTienenDato(
            int fx, int fz, int x0, int z0, int lado, boolean esperado) {
        int ladoMapa = 8 * 16;
        int[] altura = new int[ladoMapa * ladoMapa];
        java.util.Arrays.fill(altura, 64);
        byte[] tipo = new byte[altura.length];
        byte[] agua = new byte[altura.length];
        if (fx >= 0) {
            // una columna del chunk (fx,fz) a centinela = chunk sin dato. (o_-)
            altura[(fx * 16) + ladoMapa * (fz * 16)] = MermaCercano.MIN_SENTINELA;
        }
        MermaCercano.Mapa mapa = new MermaCercano.Mapa(0, 0, ladoMapa, ladoMapa, altura, tipo,
                agua, 1, new int[0]);
        assertEquals(esperado, mapa.teselaCompleta(x0, z0, lado),
                "teselaCompleta(" + x0 + "," + z0 + "," + lado + ") falta=(" + fx + "," + fz + ")"); // (o_-)
    }
}
