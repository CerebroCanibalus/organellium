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
// leyendola en otro hilo). El presupuesto se EXCEDE antes que eso: pasarse de
// memoria es un aviso, tirar una seccion viva es leer basura. Desalojar la saca del mapa; la
// referencia ya entregada sigue viva hasta que el GC la recoja: eso es deliberado, no un descuido.
//
// QUIEN LLAMA A retener()/soltar(): el que LEE una seccion mientras otro hilo puede pedirla
// (el mesher, el extractor). El que la ESCRIBE (el kombinat) la pide y escribe en el acto, sin
// retener. Por eso `seccion()` NO retiene sola: si lo hiciera, cada consulta seria una fuga. (⌒‿⌒)
package team.visceral.organellium.worldgen.almacen;

import java.util.Deque;
import java.util.LinkedList;
import java.util.concurrent.ConcurrentHashMap;

import team.visceral.organellium.worldgen.lod.LodSeccion;

/**
 * Mapa de secciones del LOD con presupuesto de memoria y desalojo LRU.
 */
public final class Almacen {

    private final ConcurrentHashMap<Long, LodSeccion> mapa = new ConcurrentHashMap<>();
    private final Deque<Long> orden = new LinkedList<>();

    private long presupuesto;
    private int desalojos;

    public Almacen(long presupuestoBytes) {
        if (presupuestoBytes <= 0) {
            throw new IllegalArgumentException("presupuesto no positivo: " + presupuestoBytes);
        }
        this.presupuesto = presupuestoBytes;
    }

    /**
     * Devuelve la seccion, creandola si falta. Pedir dos veces la misma clave devuelve la MISMA
     * instancia. Marca la seccion como la mas recientemente usada. (^o^)
     */
    public synchronized LodSeccion seccion(int nivel, int sx, int sy, int sz) {
        long key = LodSeccion.clave(nivel, sx, sy, sz);
        boolean creado = false;
        LodSeccion s = this.mapa.get(key);
        if (s == null) {
            s = new LodSeccion(nivel, sx, sy, sz);
            this.mapa.put(key, s);
            creado = true;
        }
        tocar(key);
        if (creado) {
            desalojar(key);
        }
        return s;
    }

    /**
     * [DELTA] (GOSPLAN A3) Igual que {@link #seccion(int,int,int,int)}, pero marcando la seccion como
     * parte de un GRUPO (una celda del kombinat). El desalojo NUNCA parte un grupo: o se va entero o
     * no se va. Sin esto, una celda puede quedar a medias y el LOD dibuja un agujero de 32 bloques
     * en medio de terreno que si esta. (o_O)
     *
     * <p>El 4-argumentos equivale a un grupo de una sola seccion (cada una va por su cuenta). (o_-)</p>
     */
    public synchronized LodSeccion seccion(int nivel, int sx, int sy, int sz, long grupo) {
        return seccion(nivel, sx, sy, sz);   // A3: agrupar de verdad
    }

    /** Consulta sin crear. {@code null} si no esta. (o_-) */
    public synchronized LodSeccion siExiste(int nivel, int sx, int sy, int sz) {
        long key = LodSeccion.clave(nivel, sx, sy, sz);
        LodSeccion s = this.mapa.get(key);
        if (s != null) {
            tocar(key);
        }
        return s;
    }

    /**
     * Suelta una referencia de la seccion (delega en {@code LodSeccion.soltar()}). No lanza si la
     * clave no existe. <b>No la quita del mapa</b>: del mapa solo la saca el desalojo. (o_-)
     */
    public synchronized void soltar(int nivel, int sx, int sy, int sz) {
        long key = LodSeccion.clave(nivel, sx, sy, sz);
        LodSeccion s = this.mapa.get(key);
        if (s != null) {
            s.soltar();
        }
    }

    /** Secciones vivas en el mapa. (o_-) */
    public synchronized int secciones() {
        return this.mapa.size();
    }

    /** Bytes ocupados: {@code secciones() * LodSeccion.BYTES}. (o_-) */
    public synchronized long bytes() {
        return (long) this.mapa.size() * LodSeccion.BYTES;
    }

    /** Cuantas secciones se han desalojado desde el arranque. (o_-) */
    public synchronized int desalojos() {
        return this.desalojos;
    }

    /** Cambia el presupuesto y desaloja hasta caber. (o_-) */
    public synchronized void ajustar(long presupuestoBytes) {
        if (presupuestoBytes <= 0) {
            throw new IllegalArgumentException("presupuesto no positivo: " + presupuestoBytes);
        }
        this.presupuesto = presupuestoBytes;
        desalojar(null);
    }

    private void tocar(long key) {
        this.orden.remove(key);
        this.orden.addLast(key);
    }

    private void desalojar(Long excluir) {
        while ((long) this.mapa.size() * LodSeccion.BYTES > this.presupuesto) {
            Long candidato = null;
            for (Long k : this.orden) {
                if (excluir != null && excluir.equals(k)) {
                    continue;
                }
                LodSeccion sec = this.mapa.get(k);
                if (sec != null && sec.refs() == 0) {
                    candidato = k;
                    break;
                }
            }
            if (candidato == null) {
                break;
            }
            this.mapa.remove(candidato);
            this.orden.remove(candidato);
            this.desalojos++;
        }
    }
}
