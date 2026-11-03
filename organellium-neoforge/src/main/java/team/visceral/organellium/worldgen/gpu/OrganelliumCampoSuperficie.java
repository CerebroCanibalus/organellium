// [DELTA] (2026-11-03) - Module: neoforge
//
// EL DUENO UNICO DE LA SUPERFICIE DEL ACUIFERO: un campo del MUNDO, no de la celda.
//
// POR QUE (medido el 2026-11-01, G0): `precargarTablero` = 15-16,5 ms/celda y el lote de densidad
// pide n = 14.157 puntos = 1089 columnas x 13 niveles, EXACTO: cero columnas saltadas. El tablero
// nace con la mascara de bits a cero en CADA celda, asi que su comprobacion "ya la se?" no puede
// acertar nunca; y su halo de 32 bloques (un tablero de 128x128 para una celda de 64x64) es
// justo el INTERIOR de las celdas vecinas, que ya se calculo y se tiro a la basura al cerrar la
// celda. La misma funcion pura se pagaba dos veces y el resultado se descartaba. (u_u)
//
// ACOTADO A PROPOSITO: la version vieja (un ConcurrentHashMap suelto en `Memoria`) no tenia tope,
// y en un pregen de 4096 celdas crece sin freno (~4,5 M de entradas). Aqui hay tope duro y
// desalojo por GENERACION: el valor es funcion pura de (x,z), asi que perder entradas solo cuesta
// recalcular, jamas cambia el resultado. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-11-03) La superficie preliminar del acuifero como campo del mundo, acotado y
 * compartido entre hilos. Una entrada por columna quart; la clave es la de
 * {@code BlockPos.asLong(qx, 0, qz)} (una sola verdad para el tablero y para la memoria).
 */
public final class OrganelliumCampoSuperficie {

    /**
     * Columnas que caben antes de vaciar. El conjunto de trabajo de una celda es su propio
     * interior (~289 columnas) mas el de sus 8 vecinas: 65.536 son ~225 celdas de interior, o
     * ~60 tableros completos. Sobra, y son ~3 MB de mapa. (o_-)
     */
    public static final int TOPE_POR_DEFECTO = 65536;

    private final ConcurrentHashMap<Long, Integer> valores = new ConcurrentHashMap<>();
    private final AtomicInteger cuenta = new AtomicInteger();
    private final AtomicLong desalojos = new AtomicLong();
    private final int tope;

    public OrganelliumCampoSuperficie() {
        this(TOPE_POR_DEFECTO);
    }

    public OrganelliumCampoSuperficie(int tope) {
        this.tope = Math.max(1024, tope);
    }

    /** La clave de una columna quart (la MISMA que usa {@code Memoria}). (o_-) */
    public static long clave(int qx, int qz) {
        return net.minecraft.core.BlockPos.asLong(qx, 0, qz);
    }

    /** @return el nivel, o {@code Integer.MIN_VALUE} si esa columna no esta en el campo. */
    public int superficie(int qx, int qz) {
        return superficieClave(clave(qx, qz));
    }

    public int superficieClave(long clave) {
        Integer v = this.valores.get(clave);
        return v == null ? Integer.MIN_VALUE : v;
    }

    public void marcar(int qx, int qz, int nivel) {
        marcarClave(clave(qx, qz), nivel);
    }

    public void marcarClave(long clave, int nivel) {
        Integer antes = this.valores.put(clave, nivel);
        if (antes == null && this.cuenta.incrementAndGet() > this.tope) {
            // DESALOJO POR GENERACION: O(1) amortizado y sin estructuras de edad. La carrera con
            // otro hilo que este insertando es benigna: como mucho se pierde una entrada (pura)
            // y la cuenta queda un poco baja, o sea que el siguiente vaciado llega algo mas
            // tarde. Nunca al reves, que seria vaciar en bucle. (x_x)
            this.valores.clear();
            this.cuenta.set(0);
            this.desalojos.incrementAndGet();
        }
    }

    public int columnas() {
        return this.valores.size();
    }

    public long desalojos() {
        return this.desalojos.get();
    }

    public int tope() {
        return this.tope;
    }

    public void limpiar() {
        this.valores.clear();
        this.cuenta.set(0);
    }
}
