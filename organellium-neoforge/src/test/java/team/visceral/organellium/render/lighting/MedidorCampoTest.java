// [DELTA] (2026-12-01) - Module: neoforge
//
// EL GATE DEL MEDIDOR DEL CAMPO: que el reparto por piezas sea ARITMETICA y no una linea bonita.
//
// POR QUE EXISTE: el pedido del General es "un medidor ligero integrado para saber lo que causa peor
// rendimiento". Un medidor que suma mal es peor que no tenerlo: se usa para decidir que se optimiza.
// Lo unico con aritmetica no trivial es el PERCENTIL del histograma (y su bin) y el reparto del pico;
// el resto son sumas. Aqui se fijan las dos con numeros conocidos, sin device ni hilo de render.
//
// ASCII puro. (o_-)
package team.visceral.organellium.render.lighting;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class MedidorCampoTest {

    /**
     * EL PERCENTIL: con 100 frames repartidos en bins CONOCIDOS, el p50 y el p99 caen donde toca.
     *
     * <p>El error que caza: devolver el bin del tope cuando el histograma se queda corto (lo que
     * paso el 14-11 con `p95=64.13` y un max de 372 ms). (x_x)</p>
     */
    @Test
    void elPercentilCaeEnElBinQueLeToca() {
        int[] hist = new int[MedidorCampo.BINS];
        // 50 frames en 1,0..1,25 ms (bin 4) y 49 en 10,0..10,25 ms (bin 40), 1 en 50 ms (bin 200).
        hist[4] = 50;
        hist[40] = 49;
        hist[200] = 1;
        float p50 = MedidorCampo.percentilDe(hist, 100, 0.50f);
        float p99 = MedidorCampo.percentilDe(hist, 100, 0.99f);
        assertEquals(1.125f, p50, 0.01f,
                "el p50 tiene que ser el bin 4 (1,125 ms): 50 de 100 frames");
        assertEquals(10.125f, p99, 0.01f,
                "el p99 tiene que ser el bin 40 (10,125 ms): frames 51..99");
    }

    /** Sin frames no hay percentil: cero, no el tope del histograma. (o_-) */
    @Test
    void sinFramesElPercentilEsCero() {
        assertEquals(0f, MedidorCampo.percentilDe(new int[MedidorCampo.BINS], 0, 0.5f), 1e-6f);
    }

    /**
     * **EL REPARTO DEL PICO ES DEL FRAME MAS CARO, NO DE LA MEDIA.** El uso real es "el frame se
     * sintio mal, que pieza fue": si el pico guardara la media de la ventana, la respuesta seria la
     * de siempre y el medidor no serviria. (o_-)
     */
    @Test
    void elPicoGuardaElRepartoDelPeorFrame() {
        MedidorCampo.reiniciar();
        MedidorCampo.frame();                       // el primero solo fija el reloj (y descarta)
        // Frame 1 (barato): grilla 1 ms.
        MedidorCampo.apuntaNs(MedidorCampo.GRILLA, 1_000_000L);
        MedidorCampo.frame();
        // Frame 2 (el caro): emisores 4 ms + horneado 2 ms.
        MedidorCampo.apuntaNs(MedidorCampo.EMISORES, 4_000_000L);
        MedidorCampo.apuntaNs(MedidorCampo.HORNEADO, 2_000_000L);
        MedidorCampo.frame();
        // Frame 3 (barato): grilla 1 ms.
        MedidorCampo.apuntaNs(MedidorCampo.GRILLA, 1_000_000L);
        MedidorCampo.frame();

        assertEquals(4.0f, MedidorCampo.picoMs(MedidorCampo.EMISORES), 0.01f,
                "el pico de emisores es el del frame caro (4 ms), no la media");
        assertEquals(2.0f, MedidorCampo.picoMs(MedidorCampo.HORNEADO), 0.01f,
                "el horneado solo corrio en el frame caro");
        assertEquals(1.0f, MedidorCampo.picoMs(MedidorCampo.GRILLA), 0.01f,
                "la grilla costo 1 ms en los dos frames baratos: su pico es 1");
    }

    /** `picoMs` de una pieza fuera de rango no revienta (la telemetria pregunta por indices). (o_-) */
    @Test
    void unaPiezaInexistenteNoRompe() {
        MedidorCampo.reiniciar();
        MedidorCampo.frame();                       // el primero solo fija el reloj
        MedidorCampo.apuntaNs(-1, 5_000_000L);
        MedidorCampo.apuntaNs(MedidorCampo.N, 5_000_000L);
        MedidorCampo.frame();
        for (int i = 0; i < MedidorCampo.N; i++) {
            assertEquals(0f, MedidorCampo.picoMs(i), 1e-6f,
                    "una pieza fuera de rango no puede escribir en ninguna valida");
        }
        assertEquals("?", MedidorCampo.nombre(-1));
        assertEquals("?", MedidorCampo.nombre(MedidorCampo.N));
    }
}
