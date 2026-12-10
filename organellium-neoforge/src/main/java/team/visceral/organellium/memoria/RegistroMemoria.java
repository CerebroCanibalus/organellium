// [DELTA] MEMORIA (2026-12-10) - EL REGISTRO UNICO DE SUMIDEROS DEL MOD.
//
// POR QUE UN REGISTRO Y NO MEDIR CADA COSA DONDE VIVE: si cada sistema publica su linea, el dia que
// aparece un sumidero nuevo nadie lo ve y la foto queda incompleta sin que nada falle. Con un
// registro, todo dueño se da de alta en el mismo sitio y el informe es la union: lo que no esta
// registrado se declara como hueco, no se inventa. (o_-)
//
// COSTE: una lectura por sumidero y ventana (cada 10 s por defecto). No hay trabajo por frame ni
// por chunk; el registro solo se toca al arrancar y al tomar la instantanea. (^_^)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.util.ArrayList;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * [DELTA] MEMORIA (2026-12-10) El registro estatico de sumideros. (o_-)
 */
public final class RegistroMemoria {

    /** Tope de sumideros: se queda corto y revienta al registrar, nunca pierde uno en silencio. (o_-) */
    private static final int MAX = 256;

    private static final Sumidero[] SUMIDEROS = new Sumidero[MAX];
    private static int n;

    private RegistroMemoria() {
    }

    /**
     * Da de alta un GAUGE: su valor se lee cada vez que se toma la instantanea.
     *
     * @param nombre  el nombre corto y unico (`lumina.campo`)
     * @param tipo    de que banco sale
     * @param dominio quien lo paga
     * @param lectura la lectura; NO debe llamar de vuelta al registro (se lee con el candado tomado)
     * @return el id estable para las otras operaciones
     */
    public static synchronized int registrar(String nombre, TipoMemoria tipo, Dominio dominio,
                                             LongSupplier lectura) {
        if (n >= MAX) {
            throw new IllegalStateException("RegistroMemoria lleno (" + MAX + "): sumidero " + nombre);
        }
        int id = n++;
        SUMIDEROS[id] = new Sumidero(id, nombre, tipo, dominio, lectura);
        return id;
    }

    /** Da de alta un CONTADOR manual (se mueve con {@link #fijar} y {@link #sumar}). (o_-) */
    public static int registrar(String nombre, TipoMemoria tipo, Dominio dominio) {
        return registrar(nombre, tipo, dominio, null);
    }

    /** Asigna bytes a un contador manual. (o_-) */
    public static synchronized void fijar(int id, long bytes) {
        if (id >= 0 && id < n) {
            SUMIDEROS[id].fijar(bytes);
        }
    }

    /** Suma un delta a un contador manual (negativo = se libero). (o_-) */
    public static synchronized void sumar(int id, long delta) {
        if (id >= 0 && id < n) {
            SUMIDEROS[id].sumar(delta);
        }
    }

    /** Lo que vale hoy un contador manual. (o_-) */
    public static synchronized long valor(int id) {
        return id >= 0 && id < n ? SUMIDEROS[id].manual() : 0L;
    }

    /** Una copia congelada de todos los sumideros, en orden de alta. (o_-) */
    public static synchronized List<Entrada> instantanea() {
        List<Entrada> es = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            es.add(SUMIDEROS[i].entrada());
        }
        return es;
    }

    /** Cuantos sumideros hay registrados. (o_-) */
    public static synchronized int cuantos() {
        return n;
    }

    /** Vacia el registro. SOLO para tests: en juego se registra al arrancar y no se deshace. (o_-) */
    static synchronized void reiniciar() {
        java.util.Arrays.fill(SUMIDEROS, null);
        n = 0;
    }
}
