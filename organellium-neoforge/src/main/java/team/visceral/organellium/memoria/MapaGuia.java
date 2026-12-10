// [DELTA] MEMORIA (2026-12-10) - MAPA long->objeto DE UN SOLO ESCRITOR Y MUCHOS LECTORES.
//
// POR QUE EXISTE. El motor de luz de vanilla publica una foto inmutable de su indice clonando el
// mapa ENTERO en cada lote (`swapSectionMap` -> `copy()`), porque el hilo de render lo lee sin
// candado. Medido con JFR: 4,5 GB/min de basura, y el coste crece con la vista al cuadrado (a vista
// 32 son ~100.000 secciones por clon). La foto entera es MAS de lo que el problema pide: los lectores
// solo hacen lookups puntuales y la luz ya admite consistencia eventual. Lo que de verdad hace falta
// es que CADA ENTRADA se publique de forma atomica.
//
// COMO. Tabla abierta de sondas lineales donde cada ranura es UNA referencia atomica a un `Nodo`
// inmutable (clave + valor): el lector hace una lectura acquire y ya tiene la pareja entera, sin
// candados ni fotos. El escritor es UNO (el hilo de luz) y lo comprueba en runtime: si otro hilo
// escribe, se cuenta (`conflictosDeEscritor`) en vez de romper el mapa en silencio.
//
// POR QUE NO OTRA COSA:
//   - `ConcurrentHashMap` no vale: claves boxeadas (un `Long` por entrada) y CAS que un solo
//     escritor no necesita.
//   - fastutil no es concurrente: es justo el mapa que se clona hoy.
//   - HAMT (comparticion estructural) escala en escritura pero el LECTOR paga 3-4 saltos de cache
//     por lookup en el hilo de render; aqui el lector paga la misma sonda que una tabla plana.
//
// CONTRATO:
//   - Los ESCRITORES se serializan con el candado del propio mapa (`synchronized` en
//     `poner`/`quitar`): MEDIDO en el primer run (10-12) que el motor de luz escribe desde DOS
//     hilos (el de luz y un Worker-Main), asi que "un escritor" es un supuesto FALSO del juego.
//     El candado protege solo la escritura: los LECTORES siguen sin candado.
//   - Varios hilos LEEN (`get`/`tiene`) sin candado.
//   - El resize publica una tabla NUEVA; un lector que ya tenia la vieja puede perder una entrada
//     recien metida durante ESE lookup. Es consistencia eventual declarada (la luz la admite), no
//     un fallo: la siguiente lectura ya ve la tabla nueva.
//   - Los valores NUNCA son null (null = error de uso; la ausencia se responde con null del get).
//
// ASCII puro. (o_-)
package team.visceral.organellium.memoria;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

/**
 * [DELTA] MEMORIA (2026-12-10) Indice concurrente de escritor unico. Ver la cabecera. (o_-)
 *
 * @param <V> el valor (DataLayer en el motor de luz)
 */
public final class MapaGuia<V> {

    /** Marca de borrado: conserva la cadena de sondas. (o_-) */
    private static final Nodo<?> TUMBA = new Nodo<>(0L, null);

    /** Una entrada inmutable: clave y valor se publican JUNTOS. (o_-) */
    private static final class Nodo<V> {
        final long clave;
        final V valor;

        Nodo(long clave, V valor) {
            this.clave = clave;
            this.valor = valor;
        }
    }

    /** Acceso atomico a una ranura de la tabla (una referencia por ranura). (o_-) */
    private static final VarHandle RANURA = MethodHandles.arrayElementVarHandle(Object[].class);

    /** Acceso atomico a la tabla publicada. (o_-) */
    private static final VarHandle TABLA;

    static {
        try {
            TABLA = MethodHandles.lookup().findVarHandle(MapaGuia.class, "tabla", Object[].class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    /** La tabla publicada. Las ranuras son `Nodo` (o TUMBA, o null). (o_-) */
    private volatile Object[] tabla;

    /** Entradas vivas (solo la toca el escritor). (o_-) */
    private int vivas;

    /** Tumbas presentes (solo el escritor, para decidir el rehash). (o_-) */
    private int tumbas;

    /** Rehashes hechos (telemetria). (o_-) */
    private long rehashes;

    /** El primer hilo que escribio, y cuantas veces otro hilo distinto lo hizo (la puerta). (o_-) */
    private long escritor = -1L;
    private int conflictos;

    /** Capacidad minimo (potencia de dos). (o_-) */
    private static final int MINIMA = 16;

    public MapaGuia() {
        this(MINIMA);
    }

    public MapaGuia(int capacidadInicial) {
        int c = MINIMA;
        while (c < capacidadInicial) {
            c <<= 1;
        }
        this.tabla = new Object[c];
    }

    /**
     * El valor de `clave`, o null. Lock-free: una lectura acquire por sonda, sin candado. (o_-)
     */
    @SuppressWarnings("unchecked")
    public V get(long clave) {
        Object[] t = this.tabla;
        int m = t.length - 1;
        int i = mezcla(clave) & m;
        while (true) {
            Object n = RANURA.getAcquire(t, i);
            if (n == null) {
                return null;
            }
            if (n != TUMBA && ((Nodo<V>) n).clave == clave) {
                return ((Nodo<V>) n).valor;
            }
            i = (i + 1) & m;
        }
    }

    /** Si `clave` esta viva. (o_-) */
    public boolean tiene(long clave) {
        return get(clave) != null;
    }

    /**
     * Mete o reemplaza. Devuelve el valor anterior o null. SOLO la llama el hilo escritor.
     *
     * @throws NullPointerException si el valor es null (la ausencia no se guarda: es el get)
     */
    public synchronized V poner(long clave, V valor) {
        if (valor == null) {
            throw new NullPointerException("MapaGuia no guarda null: la ausencia es el get");
        }
        anotarEscritor();
        Object[] t = this.tabla;
        int m = t.length - 1;
        int i = mezcla(clave) & m;
        int primeraTumba = -1;
        while (true) {
            Object n = RANURA.getAcquire(t, i);
            if (n == null) {
                int destino = primeraTumba >= 0 ? primeraTumba : i;
                if (primeraTumba >= 0) {
                    tumbas--;
                }
                RANURA.setRelease(t, destino, new Nodo<>(clave, valor));
                vivas++;
                if (vivas + tumbas > umbral(t.length)) {
                    // Crecer solo si las VIVAS solas ya pasan de media tabla: si el exceso es de
                    // tumbas, un rehash al mismo tamano las tira y deja carga <= 0,5. (x_x)
                    rehash(vivas > (t.length >> 1));
                }
                return null;
            }
            if (n == TUMBA) {
                if (primeraTumba < 0) {
                    primeraTumba = i;
                }
            } else {
                @SuppressWarnings("unchecked")
                Nodo<V> nodo = (Nodo<V>) n;
                if (nodo.clave == clave) {
                    RANURA.setRelease(t, i, new Nodo<>(clave, valor));
                    return nodo.valor;
                }
            }
            i = (i + 1) & m;
        }
    }

    /** Borra. Devuelve el valor anterior o null. SOLO la llama el hilo escritor. (o_-) */
    @SuppressWarnings("unchecked")
    public synchronized V quitar(long clave) {
        anotarEscritor();
        Object[] t = this.tabla;
        int m = t.length - 1;
        int i = mezcla(clave) & m;
        while (true) {
            Object n = RANURA.getAcquire(t, i);
            if (n == null) {
                return null;
            }
            if (n != TUMBA && ((Nodo<V>) n).clave == clave) {
                RANURA.setRelease(t, i, TUMBA);
                vivas--;
                tumbas++;
                return ((Nodo<V>) n).valor;
            }
            i = (i + 1) & m;
        }
    }

    /** Entradas vivas (la cuenta del escritor; para lectores es una foto). (o_-) */
    public int tamano() {
        return vivas;
    }

    /** Cuantas veces un hilo DISTINTO del primero escribio. 0 = escritor unico (la puerta). (o_-) */
    public int conflictosDeEscritor() {
        return conflictos;
    }

    /** Una linea con el estado de la puerta y del rehash. (o_-) */
    public String diagnostico() {
        return "entradas=" + vivas + " tumbas=" + tumbas + " rehashes=" + rehashes
                + " conflictosDeEscritor=" + conflictos;
    }

    /** Anota el hilo que escribe: la puerta de "escritor unico", en runtime. (o_-) */
    private void anotarEscritor() {
        long id = Thread.currentThread().getId();
        if (escritor == -1L) {
            escritor = id;
        } else if (escritor != id) {
            conflictos++;
            escritor = id;   // sigue dejando escribir: el informe lo dira (o_-)
        }
    }

    /**
     * Rehace la tabla. Con `crecer` dobla; sin el, misma capacidad solo para tirar tumbas. El
     * escritor puede tardar lo que quiera: los lectores siguen en la tabla vieja, que ya no cambia.
     */
    @SuppressWarnings("unchecked")
    private void rehash(boolean crecer) {
        Object[] vieja = this.tabla;
        int cap = crecer ? vieja.length << 1 : vieja.length;
        Object[] nueva = new Object[cap];
        int m = cap - 1;
        for (int i = 0; i < vieja.length; i++) {
            Object n = RANURA.getAcquire(vieja, i);
            if (n == null || n == TUMBA) {
                continue;
            }
            Nodo<V> nodo = (Nodo<V>) n;
            int j = mezcla(nodo.clave) & m;
            while (RANURA.getAcquire(nueva, j) != null) {
                j = (j + 1) & m;
            }
            RANURA.setRelease(nueva, j, nodo);
        }
        tumbas = 0;
        rehashes++;
        TABLA.setRelease(this, nueva);
    }

    private static int umbral(int capacidad) {
        return capacidad - (capacidad >>> 2);   // 75 % (o_-)
    }

    /** Mezcla de la clave (finalizador murmur3): dispersa los bits bajos de SectionPos. (o_-) */
    private static int mezcla(long k) {
        k ^= k >>> 33;
        k *= 0xff51afd7ed558ccdL;
        k ^= k >>> 33;
        k *= 0xc4ceb9fe1a85ec53L;
        k ^= k >>> 33;
        return (int) k;
    }
}
