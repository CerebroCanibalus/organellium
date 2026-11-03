// [DELTA] (2026-11-03) - Module: neoforge
//
// EL CAMPO DE LAS 5 HOJAS DEL ACUIFERO: los valores (erosion, depth, floodedness, spread, lava) de
// cada CELDA DE REJILLA (gx, gy, gz), cacheados por mundo.
//
// POR QUE: son funciones puras de la posicion, y la rejilla de una celda de 64x64 abarca 6x6xgsY
// celdas de rejilla para un span de 4 => cada centro lo vuelve a pedir la celda vecina. El camino
// device lo evaluaba ENTERO en cada celda (`loteHojasTodo`, "sin mirar la memo": decision del
// 2026-10-26 que tenia sentido cuando el lote era una sola onda barata, y dejo de tenerlo cuando
// cada lote cuesta 5 despachos).
//
// ACOTADO A PROPOSITO, igual que `OrganelliumCampoSuperficie`: tope duro y desalojo por generacion.
// El valor es puro, asi que perder entradas solo cuesta recalcular. (o_-)
package team.visceral.organellium.worldgen.gpu;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * [DELTA] (2026-11-03) Las 5 hojas del acuifero por celda de rejilla, acotadas y compartidas entre
 * hilos. Una entrada = un {@code double[5]}.
 */
public final class OrganelliumCampoHojas {

    /** Celdas de rejilla que caben antes de vaciar (~2.700 por celda completa: sobra). (o_-) */
    public static final int TOPE_POR_DEFECTO = 65536;

    private final ConcurrentHashMap<Long, double[]> celdas = new ConcurrentHashMap<>();
    private final AtomicInteger cuenta = new AtomicInteger();
    private final AtomicLong desalojos = new AtomicLong();
    private final int tope;

    public OrganelliumCampoHojas() {
        this(TOPE_POR_DEFECTO);
    }

    public OrganelliumCampoHojas(int tope) {
        this.tope = Math.max(1024, tope);
    }

    /** @return los 5 valores de esa celda de rejilla, o {@code null} si no esta. */
    public double[] celda(int gx, int gy, int gz) {
        return this.celdas.get(net.minecraft.core.BlockPos.asLong(gx, gy, gz));
    }

    public void guardar(int gx, int gy, int gz, double[] cinco) {
        long clave = net.minecraft.core.BlockPos.asLong(gx, gy, gz);
        double[] antes = this.celdas.put(clave, cinco);
        if (antes == null && this.cuenta.incrementAndGet() > this.tope) {
            // Desalojo por generacion: O(1) amortizado y benigno (el valor es puro). (x_x)
            this.celdas.clear();
            this.cuenta.set(0);
            this.desalojos.incrementAndGet();
        }
    }

    public int columnas() {
        return this.celdas.size();
    }

    public long desalojos() {
        return this.desalojos.get();
    }

    public int tope() {
        return this.tope;
    }

    public void limpiar() {
        this.celdas.clear();
        this.cuenta.set(0);
    }
}
