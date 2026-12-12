// [DELTA] (2026-10-30) - Module: neoforge
//
// EL ALMACEN: el mapa de secciones del LOD con presupuesto.
//
// La semantica esta escrita aqui y en AlmacenTest + AlmacenGruposTest; el test es el contrato.
// No se cambia ninguna firma publica sin cambiar el test primero. (o_-)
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
// DESALOJO POR GRUPO (A3, 30-10): una celda del kombinat son 48 secciones y se van JUNTAS. MEDIDO:
// 48 celdas escritas y 13 secciones desalojadas sueltas = trozos de celda, y el LOD dibuja un
// agujero de 32 bloques en medio de terreno que si tiene. Un grupo con UNA seccion viva tampoco se
// puede desalojar (se salta entero y se busca otro). (o_O)
//
// QUIEN LLAMA A retener()/soltar(): el que LEE una seccion mientras otro hilo puede pedirla
// (el mesher, el extractor). El que la ESCRIBE (el kombinat) la pide y escribe en el acto, sin
// retener. Por eso `seccion()` NO retiene sola: si lo hiciera, cada consulta seria una fuga. (⌒‿⌒)
package team.visceral.organellium.worldgen.almacen;

import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import team.visceral.organellium.worldgen.lod.LodSeccion;

/**
 * Mapa de secciones del LOD con presupuesto de memoria y desalojo LRU.
 */
public final class Almacen {

    // [DELTA] MEMORIA (2026-12-11): fastutil, NO `ConcurrentHashMap<Long, ...>`.
    //
    // MEDIDO con JFR: `Almacen.siExiste` alocaba 0,19 GB en 75 s solo por el autoboxing de la clave
    // (`mapa.get(long)` boxea a `Long` en cada consulta), y `seccion()` pagaba tres o cuatro cajas
    // por llamada (mapa, grupoDe y los dos `LinkedList.remove/addLast` del LRU). La clase entera
    // trabaja bajo `synchronized` (su candado de instancia), asi que la concurrencia de
    // `ConcurrentHashMap` no se usaba: un mapa de primitivas bajo el MISMO candado da la misma
    // semantica sin una sola caja. (x_x)
    private final Long2ObjectOpenHashMap<LodSeccion> mapa = new Long2ObjectOpenHashMap<>();
    /** [DELTA] (A3) clave de seccion -> clave de grupo. Sin grupo, la seccion es su propio grupo. (o_-) */
    private final Long2LongOpenHashMap grupoDe = new Long2LongOpenHashMap();
    /** LRU por orden de insercion (fastutil: sin cajas; `remove` + `add` = mover al final). (o_-) */
    private final LongLinkedOpenHashSet orden = new LongLinkedOpenHashSet();

    private long presupuesto;
    private int desalojos;

    /**
     * [DELTA] (2026-10-31, M1) TOTAL CORRIENTE de bytes, para que `desalojar` no recorra el mapa en
     * cada seccion creada.
     *
     * <p>Con `bytes()` exacto (O(n)) y `desalojar` llamado en CADA creacion, el voxelizador pagaba
     * n recorridos por celda: con miles de secciones eso es O(n^2) en la fase que escribe el mundo.
     * Ahora el caso normal es O(1) y el recorrido exacto solo se paga cuando de verdad hay que
     * desalojar. (x_x)</p>
     *
     * <p>Se DESVIA hacia arriba cuando una seccion crece (la paleta y la tabla se reasignan al
     * anadir valores), asi que al entrar en el bucle de desalojo se recalcula exacto una vez. (o_-)</p>
     */
    private long usado;

    public Almacen(long presupuestoBytes) {
        if (presupuestoBytes <= 0) {
            throw new IllegalArgumentException("presupuesto no positivo: " + presupuestoBytes);
        }
        this.presupuesto = presupuestoBytes;
    }

    /**
     * Devuelve la seccion, creandola si falta. Pedir dos veces la misma clave devuelve la MISMA
     * instancia. Marca la seccion como la mas recientemente usada. (^o^)
     *
     * <p>Equivale a un grupo de una sola seccion: cada una se desaloja por su cuenta. (o_-)</p>
     */
    public synchronized LodSeccion seccion(int nivel, int sx, int sy, int sz) {
        long key = LodSeccion.clave(nivel, sx, sy, sz);
        boolean creado = false;
        LodSeccion s = this.mapa.get(key);
        if (s == null) {
            s = new LodSeccion(nivel, sx, sy, sz);
            this.mapa.put(key, s);
            this.usado += s.bytes();
            creado = true;
        }
        this.grupoDe.put(key, key);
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
     * <p>Si la seccion ya existia, el grupo que manda es el del ULTIMO que la pidio. Hoy el unico que
     * pide con grupo es el voxelizador (siempre el mismo por celda), asi que no hay ambiguedad. (o_-)</p>
     */
    public synchronized LodSeccion seccion(int nivel, int sx, int sy, int sz, long grupo) {
        long key = LodSeccion.clave(nivel, sx, sy, sz);
        boolean creado = false;
        LodSeccion s = this.mapa.get(key);
        if (s == null) {
            s = new LodSeccion(nivel, sx, sy, sz);
            this.mapa.put(key, s);
            this.usado += s.bytes();
            creado = true;
        }
        this.grupoDe.put(key, grupo);
        tocar(key);
        if (creado) {
            desalojar(key);
        }
        return s;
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

    /**
     * Bytes ocupados de VERDAD: la suma de lo que ocupa cada seccion paletizada.
     *
     * <p>[DELTA] (2026-10-31, M1) Antes era {@code size * LodSeccion.BYTES} (256 KB por seccion, el
     * peor caso). Con la paleta la seccion ocupa ~66 KB, asi que ese numero mentia por 4x: la sonda
     * decia 190 MB cuando habia 50. Ahora se suma lo real. (o_-)</p>
     */
    public synchronized long bytes() {
        long total = 0;

        for (LodSeccion s : this.mapa.values()) {
            total += s.bytes();
        }

        return total;
    }

    /** Cuantas secciones se han desalojado desde el arranque. (o_-) */
    public synchronized int desalojos() {
        return this.desalojos;
    }

    /**
     * [DELTA] (GOSPLAN A3) Saca la seccion del mapa SIN pasar por el desalojo. Es lo que usa el mip
     * para soltar el nivel 0 cuando su padre ya existe.
     *
     * <p>No hace nada si la seccion no esta o si tiene {@code refs > 0} (alguien la esta leyendo):
     * la regla de nunca tirar una seccion viva vale tambien aqui. (o_-)</p>
     *
     * @return {@code true} si se saco
     */
    public synchronized boolean quitar(int nivel, int sx, int sy, int sz) {
        long key = LodSeccion.clave(nivel, sx, sy, sz);
        LodSeccion s = this.mapa.get(key);
        if (s == null || s.refs() != 0) {
            return false;
        }
        this.mapa.remove(key);
        this.orden.remove(key);
        this.grupoDe.remove(key);
        this.usado -= s.bytes();
        return true;
    }

    /**
     * [DELTA] (GOSPLAN A3) Las secciones TERMINADAS de un nivel que caen en la caja, YA RETENIDAS.
     *
     * <p>Es la puerta del renderer: mesea lo que hay en el almacen alrededor de la camara. Dos cosas
     * que no se pueden saltar: solo devuelve las {@link LodSeccion#listo()} (una seccion a medio
     * escribir es terreno que falta) y las RETIENE, porque el desalojo no tira una seccion con
     * {@code refs > 0} y sin retener el mesher leeria un array que ya no esta. **El que llama TIENE
     * que soltarlas**, una por una. (o_O)</p>
     */
    public synchronized java.util.List<LodSeccion> retenerListas(int nivel,
                                                                 int sx0, int sy0, int sz0,
                                                                 int sx1, int sy1, int sz1) {
        java.util.List<LodSeccion> fuera = new java.util.ArrayList<>();

        for (int sy = sy0; sy <= sy1; sy++) {
            for (int sz = sz0; sz <= sz1; sz++) {
                for (int sx = sx0; sx <= sx1; sx++) {
                    LodSeccion s = this.mapa.get(LodSeccion.clave(nivel, sx, sy, sz));

                    if (s != null && s.listo()) {
                        s.retener();
                        fuera.add(s);
                    }
                }
            }
        }

        return fuera;
    }

    /**
     * [DELTA] (2026-10-31, D1) Hay ALGUNA seccion terminada de esta columna vertical?
     *
     * <p>Es la pregunta que hace el LOD para decidir si puede dibujar a un nivel o tiene que subir
     * al padre. NO retiene nada y NO toca el orden LRU: es una consulta, no un uso, y retener
     * 2.000 columnas por pasada para preguntar "hay algo?" seria un churn de refcounts a cambio de
     * nada. (o_-)</p>
     *
     * <p>El barrido es por `sy` (12 secciones a nivel 0, 3 a nivel 2), no por el cubo entero: la
     * columna es lo que se dibuja. (⌒‿⌒)</p>
     */
    public synchronized boolean hayColumna(int nivel, int sx, int sz, int syMin, int syMax) {
        for (int sy = syMin; sy <= syMax; sy++) {
            LodSeccion s = this.mapa.get(LodSeccion.clave(nivel, sx, sy, sz));

            if (s != null && s.listo()) {
                return true;
            }
        }

        return false;
    }

    /** Cambia el presupuesto y desaloja hasta caber. (o_-) */
    public synchronized void ajustar(long presupuestoBytes) {
        if (presupuestoBytes <= 0) {
            throw new IllegalArgumentException("presupuesto no positivo: " + presupuestoBytes);
        }
        this.presupuesto = presupuestoBytes;
        desalojar();
    }

    private void tocar(long key) {
        this.orden.remove(key);
        this.orden.add(key);          // al final = el mas reciente del LRU (sin cajas) (o_-)
    }

    /**
     * Saca secciones hasta caber. La unidad es el GRUPO: se busca el grupo mas viejo de la LRU cuyas
     * secciones sean TODAS desalojables y se va entero. (x_x)
     *
     * <p>El barrido es O(n) por candidata y n esta acotado por el presupuesto (1024 secciones con el
     * defecto): no hace falta nada mas fino, y una estructura por grupo costaria mas de lo que
     * ahorra. (o_-)</p>
     */
    private void desalojar() {
        desalojar(0L, false);
    }

    /** Desaloja sin tocar la seccion {@code excluir} (la que se acaba de crear). (o_-) */
    private void desalojar(long excluir) {
        desalojar(excluir, true);
    }

    private void desalojar(long excluir, boolean hayExcluir) {
        // [DELTA] (2026-10-31, M1) EL PRESUPUESTO SE MIDE CON LOS BYTES REALES, no con
        // `size * 256 KB`. Con la seccion paletizada cada una ocupa ~66 KB, asi que contar 256 KB
        // por seccion DESPERDICIABA el 75 % del presupuesto: el almacen desalojaba creyendo que
        // estaba lleno cuando le sobraban tres cuartas partes. (x_x)
        //
        // Y el total es CORRIENTE: recalcularlo aqui recorreria el mapa entero en cada seccion
        // creada, o sea O(n^2) en la fase que escribe el mundo. El exacto se paga UNA vez, y solo
        // cuando de verdad hay que desalojar. (o_-)
        long usado = this.usado;

        if (usado > this.presupuesto) {
            usado = bytes();
            this.usado = usado;
        }

        while (usado > this.presupuesto) {
            long candidato = 0L;
            boolean hayCandidato = false;
            LongIterator it = this.orden.iterator();
            while (it.hasNext()) {
                long k = it.nextLong();
                if (hayExcluir && k == excluir) {
                    continue;
                }
                LodSeccion sec = this.mapa.get(k);
                if (sec == null || sec.refs() != 0) {
                    continue;
                }
                long grupo = grupoDe(k);
                if (grupoEnteroDesalojable(grupo)) {
                    candidato = grupo;
                    hayCandidato = true;
                    break;
                }
            }
            if (!hayCandidato) {
                break;   // todo lo que queda esta vivo: mejor pasarse de memoria que tirar algo vivo (o_O)
            }

            // Recoger primero y borrar despues: no se toca el mapa mientras se recorre. (x_x)
            LongArrayList aBorrar = new LongArrayList();
            LongIterator kit = this.mapa.keySet().iterator();
            while (kit.hasNext()) {
                long k = kit.nextLong();
                if (grupoDe(k) == candidato) {
                    aBorrar.add(k);
                }
            }
            for (int i = 0; i < aBorrar.size(); i++) {
                long k = aBorrar.getLong(i);
                LodSeccion fuera = this.mapa.remove(k);

                if (fuera != null) {
                    usado -= fuera.bytes();
                }

                this.orden.remove(k);
                this.grupoDe.remove(k);
                this.desalojos++;
            }

            this.usado = usado;
        }
    }

    /** El grupo de una seccion: ella misma si no tiene (sin cajas). (o_-) */
    private long grupoDe(long k) {
        return this.grupoDe.containsKey(k) ? this.grupoDe.get(k) : k;
    }

    /** Todas las secciones del grupo tienen {@code refs == 0}. (o_-) */
    private boolean grupoEnteroDesalojable(long grupo) {
        LongIterator kit = this.mapa.keySet().iterator();
        while (kit.hasNext()) {
            long k = kit.nextLong();
            if (grupoDe(k) != grupo) {
                continue;
            }
            LodSeccion s = this.mapa.get(k);
            if (s == null || s.refs() != 0) {
                return false;
            }
        }
        return true;
    }
}
