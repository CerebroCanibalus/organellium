// [DELTA] MEMORIA (2026-12-10) - Module: neoforge
//
// LA PUERTA DEL REGISTRO: que un gauge, un contador y un pico sean lo que dicen ser.
//
// POR QUE EXISTE: el registro es el unico punto donde un subsistema declara memoria; si un gauge
// roto tumbara el medidor, el instrumento seria la causa del crash que intenta medir. Se fija el
// contrato completo con un sumidero que revienta a proposito. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class RegistroMemoriaTest {

    @BeforeEach
    void limpiar() {
        RegistroMemoria.reiniciar();
    }

    /** Un gauge se lee en cada instantanea y su pico sobrevive a la bajada. (o_-) */
    @Test
    void unGaugeSeLeeYActualizaSuPico() {
        long[] valor = {100L};
        RegistroMemoria.registrar("g", TipoMemoria.GPU, Dominio.LUMINA, () -> valor[0]);
        assertEquals(100L, RegistroMemoria.instantanea().get(0).actual());
        valor[0] = 300L;
        assertEquals(300L, RegistroMemoria.instantanea().get(0).actual());
        valor[0] = 200L;
        Entrada e = RegistroMemoria.instantanea().get(0);
        assertEquals(200L, e.actual(), "el actual es lo que dice el gauge");
        assertEquals(300L, e.pico(), "el pico es el maximo visto, no el ultimo");
    }

    /** Un contador manual suma, resta y fija, y su pico no baja cuando el valor baja. (o_-) */
    @Test
    void unContadorManualSumaYAsigna() {
        int id = RegistroMemoria.registrar("c", TipoMemoria.DIRECT, Dominio.STAGING);
        RegistroMemoria.sumar(id, 100L);
        RegistroMemoria.sumar(id, -40L);
        assertEquals(60L, RegistroMemoria.valor(id));
        RegistroMemoria.fijar(id, 10L);
        Entrada e = RegistroMemoria.instantanea().get(0);
        assertEquals(10L, e.actual());
        assertEquals(100L, e.pico(), "el pico se queda con lo que hubo, aunque ahora haya menos");
    }

    /**
     * **UN GAUGE QUE REVIENTA NO TUMBA EL REGISTRO.** Devuelve -1 ("no disponible") y el informe lo
     * escribe `?`: un instrumento no puede ser la causa del crash que intenta medir. (x_x)
     */
    @Test
    void unGaugeRotoSeDeclaraYNoRompe() {
        RegistroMemoria.registrar("roto", TipoMemoria.OTRA, Dominio.OTRO, () -> {
            throw new IllegalStateException("fallo a proposito");
        });
        Entrada e = RegistroMemoria.instantanea().get(0);
        assertEquals(-1L, e.actual());
        assertEquals("?", FormatoMemoria.bytes(e.actual()));
    }

    /** El tope de sumideros no se come en silencio: al llenarse, registrar revienta. (o_-) */
    @Test
    void noSePierdeUnSumideroEnSilencio() {
        for (int i = 0; i < 256; i++) {
            RegistroMemoria.registrar("s" + i, TipoMemoria.OTRA, Dominio.OTRO);
        }
        assertEquals(256, RegistroMemoria.cuantos());
        boolean revento = false;
        try {
            RegistroMemoria.registrar("unoMas", TipoMemoria.OTRA, Dominio.OTRO);
        } catch (IllegalStateException e) {
            revento = true;
        }
        assertTrue(revento, "el 257 tiene que fallar, no perderse");
    }
}
