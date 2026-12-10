// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA PUERTA DEL RSS: que el parseo del status de Linux sea exacto y que lo que falta se declare.
//
// POR QUE EXISTE: el RSS es el numero que decide si el juego cabe en una PC mala; leerlo mal (kB por
// B, o una linea ausente como 0) cambia la conclusion. La lectura nativa no se puede probar sin
// device ni plataforma, pero el parseo SI: es una funcion pura sobre un texto conocido. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.stream.Stream;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class MemoriaRssTest {

    /** Un status con VmRSS da bytes (kB * 1024); sin la linea o con basura, -1. (o_-) */
    @ParameterizedTest
    @MethodSource("estados")
    void elRssSeLeeDelStatus(final String texto, final long esperado) {
        assertEquals(esperado, MemoriaRss.rssDesdeEstado(texto));
    }

    static Stream<Arguments> estados() {
        return Stream.of(
                Arguments.of("Name:\tjava\nVmRSS:\t  123456 kB\nThreads:\t30\n", 123456L * 1024L),
                Arguments.of("VmPeak:\t  900000 kB\nVmRSS:\t  1 kB\n", 1024L),
                Arguments.of("Name:\tjava\nThreads:\t30\n", -1L),
                Arguments.of("VmRSS:\t  no-es-un-numero kB\n", -1L));
    }
}
