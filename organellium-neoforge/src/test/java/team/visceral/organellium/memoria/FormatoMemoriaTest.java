// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA PUERTA DEL FORMATO: que un tamano se lea en su unidad y que el resumen este ORDENADO.
//
// POR QUE EXISTE: el medidor se usa para decidir que se optimiza; si "128.0M" no son los bytes que
// dice, la decision se toma sobre una mentira. Lo unico con aritmetica no trivial es el cambio de
// unidad y el orden por dominio, y las dos son funciones puras: se fijan aqui con numeros conocidos.
//
// ASCII puro. (o_-)
package team.visceral.organellium.memoria;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class FormatoMemoriaTest {

    /** Bytes -> unidad legible. El -1 es "no disponible" y se escribe `?`, nunca `0`. (o_-) */
    @ParameterizedTest
    @CsvSource({
            "0,0B",
            "1023,1023B",
            "1024,1.0K",
            "1536,1.5K",
            "1048576,1.0M",
            "134217728,128.0M",
            "1099511627776,1.0T",
            "-1,?"
    })
    void elTamanoSeLeeEnSuUnidad(final long bytes, final String esperado) {
        assertEquals(esperado, FormatoMemoria.bytes(bytes));
    }

    /**
     * El resumen suma por dominio, descarta lo no disponible y ordena de MAYOR a menor: la primera
     * palabra tiene que ser siempre el que mas traga, que es la pregunta. (o_-)
     */
    @Test
    void elResumenOrdenaPorDominioYDeMayorAMenor() {
        List<Entrada> es = List.of(
                new Entrada(0, "a", TipoMemoria.GPU, Dominio.LOD, 10L, 10L),
                new Entrada(1, "b", TipoMemoria.GPU, Dominio.LUMINA, 2048L, 2048L),
                new Entrada(2, "c", TipoMemoria.HEAP, Dominio.LUMINA, 1024L, 1024L),
                new Entrada(3, "d", TipoMemoria.GPU, Dominio.CHUNKS, -1L, 0L));
        assertEquals("lumina=3.0K lod=10B", FormatoMemoria.resumenPorDominio(es));
    }

    /** Una entrada de detalle lleva nombre, tipo/dueno y las dos cifras. (o_-) */
    @Test
    void laEntradaDeDetalleLlevaTodo() {
        assertEquals("sumidero lumina.campo gpu/lumina actual=128.0K pico=256.0K",
                FormatoMemoria.entrada(
                        new Entrada(0, "lumina.campo", TipoMemoria.GPU, Dominio.LUMINA,
                                131072L, 262144L)));
    }
}
