// [DELTA] MEMORIA (2026-12-10) - UN SUMIDERO: UN NOMBRE, UN TIPO, UN DUENO Y UNA LECTURA.
//
// Hay dos clases de sumidero y las dos caben aqui: un GAUGE (lo lee su proveedor cada vez que se
// toma la instantanea; el atlas de LUMINA, la VRAM del vendor) y un CONTADOR (alguien le suma y le
// resta bytes a mano; una arena, una cola). El gauge nunca guarda estado propio; el contador si, y
// ese estado es el que se lleva el pico. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.util.function.LongSupplier;

/**
 * [DELTA] MEMORIA (2026-12-10) Un sumidero vivo del registro. (o_-)
 */
final class Sumidero {

    final int id;
    final String nombre;
    final TipoMemoria tipo;
    final Dominio dominio;

    /** La lectura del gauge, o null si es un contador manual. (o_-) */
    private final LongSupplier lectura;

    /** Lo que vale un contador manual. (o_-) */
    private long manual;

    /** El maximo visto desde que se registro. (o_-) */
    private long pico;

    Sumidero(int id, String nombre, TipoMemoria tipo, Dominio dominio, LongSupplier lectura) {
        this.id = id;
        this.nombre = nombre;
        this.tipo = tipo;
        this.dominio = dominio;
        this.lectura = lectura;
    }

    /**
     * Bytes ahora. Un gauge que revienta NO tumba al medidor: devuelve -1 ("no disponible") y el
     * informe lo omite. Un instrumento no puede ser la causa del crash que intenta medir. (x_x)
     */
    long actual() {
        if (lectura == null) {
            return manual;
        }
        try {
            return Math.max(0L, lectura.getAsLong());
        } catch (Throwable t) {
            return -1L;
        }
    }

    /** Asigna el valor de un contador manual (y actualiza el pico). (o_-) */
    void fijar(long bytes) {
        manual = bytes;
        if (bytes > pico) {
            pico = bytes;
        }
    }

    /** Suma un delta a un contador manual (negativo = se libero). (o_-) */
    void sumar(long delta) {
        fijar(manual + delta);
    }

    /** El valor actual de un contador manual (para `sumar`). (o_-) */
    long manual() {
        return manual;
    }

    /** Congela una lectura y actualiza el pico con lo que haya entrado por el gauge. (o_-) */
    Entrada entrada() {
        long a = actual();
        if (a > pico) {
            pico = a;
        }
        return new Entrada(id, nombre, tipo, dominio, a, pico);
    }
}
