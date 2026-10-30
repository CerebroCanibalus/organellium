// [DELTA] (2026-10-30) - Module: neoforge
//
// EL ALMACEN: el mapa de secciones del LOD con presupuesto.
//
// ESQUELETO. La semantica esta escrita aqui y en AlmacenTest; el cuerpo lo pone B1.
// No se cambia ninguna firma publica: el test es el contrato. (o_-)
//
// POR QUE EXISTE: hoy el terreno vive en el chunk y se tira al cerrarlo. Este es el unico sitio
// donde vive de verdad, y por eso es **regenerable**: el mundo es determinista, asi que desalojar
// no pierde nada, solo obliga a recalcular. No hay disco, no hay save-queue, no hay corrupcion. (o_-)
//
// DESALOJO: LRU por acceso, y **nunca** una seccion con `refs > 0` (el mesher puede estar
// leyendola en otro hilo). Desalojar la saca del mapa; la referencia ya entregada sigue viva
// hasta que el GC la recoja: eso es deliberado, no un descuido. (⌒‿⌒)
package team.visceral.organellium.worldgen.almacen;

import team.visceral.organellium.worldgen.lod.LodSeccion;

/**
 * Mapa de secciones del LOD con presupuesto de memoria y desalojo LRU.
 */
public final class Almacen {

    private final long presupuestoInicial;

    public Almacen(long presupuestoBytes) {
        if (presupuestoBytes <= 0) {
            throw new IllegalArgumentException("presupuesto no positivo: " + presupuestoBytes);
        }
        this.presupuestoInicial = presupuestoBytes;
    }

    /**
     * Devuelve la seccion, creandola si falta. Pedir dos veces la misma clave devuelve la MISMA
     * instancia. Marca la seccion como la mas recientemente usada. (^o^)
     */
    public LodSeccion seccion(int nivel, int sx, int sy, int sz) {
        throw new UnsupportedOperationException("B1: implementar seccion()");
    }

    /** Consulta sin crear. {@code null} si no esta. (o_-) */
    public LodSeccion siExiste(int nivel, int sx, int sy, int sz) {
        throw new UnsupportedOperationException("B1: implementar siExiste()");
    }

    /** Suelta una referencia. No lanza si la clave no existe. (o_-) */
    public void soltar(int nivel, int sx, int sy, int sz) {
        throw new UnsupportedOperationException("B1: implementar soltar()");
    }

    /** Secciones vivas en el mapa. (o_-) */
    public int secciones() {
        throw new UnsupportedOperationException("B1: implementar secciones()");
    }

    /** Bytes ocupados: {@code secciones() * LodSeccion.BYTES}. (o_-) */
    public long bytes() {
        throw new UnsupportedOperationException("B1: implementar bytes()");
    }

    /** Cuantas secciones se han desalojado desde el arranque. (o_-) */
    public int desalojos() {
        throw new UnsupportedOperationException("B1: implementar desalojos()");
    }

    /** Cambia el presupuesto y desaloja hasta caber. (o_-) */
    public void ajustar(long presupuestoBytes) {
        throw new UnsupportedOperationException("B1: implementar ajustar()");
    }
}
