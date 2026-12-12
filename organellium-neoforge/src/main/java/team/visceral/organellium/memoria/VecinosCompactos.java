// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// LA TABLA DE VECINOS DE UN BlockState, PLANA.
//
// QUE PASA HOY (medido con JFR, muestras de objetos viejos): `StateHolder.populateNeighbours` guarda
// por CADA estado un `ArrayTable`, y su constructor fabrica dos `ImmutableMap` de indices (fila =
// propiedad, columna = valor). Eso es el 100 % de los 440.333 `ImmutableMapEntry` vivos del
// cliente. La tabla solo se usa como `get(propiedad, valor)` en `setValue`/`trySetValue`.
//
// LA FORMA NUEVA: un array plano con el MISMO contenido util (`S` por (propiedad, valor)), y los
// indices se calculan al vuelo: la posicion de la propiedad en la lista del estado (normalmente
// 1-4, comparacion por IDENTIDAD) y la del valor dentro de la propiedad (2-6, por equals). Ni un
// mapa, ni una entrada, ni una caja por estado.
//
// SOLO SE IMPLEMENTA LO QUE EL JUEGO USA: `get`, `isEmpty` y las consultas de lectura basicas. Las
// mutaciones y las vistas (`rowMap`, `columnMap`, ...) lanzan `UnsupportedOperationException`: el
// campo es privado de `StateHolder` y nadie las llama; si algun dia alguien lo hace, lo dice en vez
// de mentir con una vista a medias. (o_-)
//
// ASCII puro.
package team.visceral.organellium.memoria;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.Table;
import com.google.common.collect.Tables;
import net.minecraft.world.level.block.state.properties.Property;

public final class VecinosCompactos<S> implements Table<Property<?>, Comparable<?>, S> {

    private final Property<?>[] propiedades;
    private final int[] desplazamiento;
    private final Object[] plano;      // S[] borrado
    private final int tamano;

    private VecinosCompactos(Property<?>[] propiedades, int[] desplazamiento, Object[] plano, int tamano) {
        this.propiedades = propiedades;
        this.desplazamiento = desplazamiento;
        this.plano = plano;
        this.tamano = tamano;
    }

    /**
     * Convierte la tabla de vanilla en el array plano.
     *
     * @param tabla la tabla de vecinos que construyo `populateNeighbours`
     * @param orden las propiedades del estado EN EL ORDEN del `StateHolder`
     */
    public static <S> VecinosCompactos<S> de(Table<Property<?>, Comparable<?>, S> tabla,
                                             Collection<Property<?>> orden) {
        Property<?>[] propiedades = orden.toArray(new Property<?>[0]);
        int[] desplazamiento = new int[propiedades.length];
        int total = 0;
        for (int i = 0; i < propiedades.length; i++) {
            desplazamiento[i] = total;
            total += propiedades[i].getPossibleValues().size();
        }
        Object[] plano = new Object[total];
        int tamano = 0;
        for (int i = 0; i < propiedades.length; i++) {
            int j = 0;
            for (Comparable<?> valor : propiedades[i].getPossibleValues()) {
                S vecino = tabla.get(propiedades[i], valor);
                plano[desplazamiento[i] + j] = vecino;
                if (vecino != null) {
                    tamano++;
                }
                j++;
            }
        }
        return new VecinosCompactos<>(propiedades, desplazamiento, plano, tamano);
    }

    @Override
    @SuppressWarnings("unchecked")
    public S get(Object fila, Object columna) {
        if (!(fila instanceof Property<?> propiedad) || !(columna instanceof Comparable<?> valor)) {
            return null;
        }
        for (int i = 0; i < this.propiedades.length; i++) {
            if (this.propiedades[i] == propiedad) {
                int j = indiceDeValor(propiedad, valor);
                return j < 0 ? null : (S) this.plano[this.desplazamiento[i] + j];
            }
        }
        return null;
    }

    @Override
    public boolean isEmpty() {
        return this.tamano == 0;
    }

    @Override
    public int size() {
        return this.tamano;
    }

    @Override
    public boolean contains(Object fila, Object columna) {
        return get(fila, columna) != null;
    }

    @Override
    public boolean containsRow(Object fila) {
        for (Property<?> p : this.propiedades) {
            if (p == fila) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean containsColumn(Object columna) {
        for (Property<?> p : this.propiedades) {
            if (indiceDeValor(p, (Comparable<?>) columna) >= 0) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean containsValue(Object valor) {
        for (Object v : this.plano) {
            if (valor.equals(v)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public Set<Cell<Property<?>, Comparable<?>, S>> cellSet() {
        Set<Cell<Property<?>, Comparable<?>, S>> celdas = new LinkedHashSet<>();
        for (int i = 0; i < this.propiedades.length; i++) {
            Property<?> propiedad = this.propiedades[i];
            int j = 0;
            for (Comparable<?> valor : propiedad.getPossibleValues()) {
                @SuppressWarnings("unchecked")
                S vecino = (S) this.plano[this.desplazamiento[i] + j];
                if (vecino != null) {
                    celdas.add(Tables.immutableCell(propiedad, valor, vecino));
                }
                j++;
            }
        }
        return celdas;
    }

    @Override
    public Set<Property<?>> rowKeySet() {
        Set<Property<?>> filas = new LinkedHashSet<>();
        for (Property<?> p : this.propiedades) {
            filas.add(p);
        }
        return filas;
    }

    @Override
    public Set<Comparable<?>> columnKeySet() {
        Set<Comparable<?>> columnas = new LinkedHashSet<>();
        for (Property<?> p : this.propiedades) {
            columnas.addAll(p.getPossibleValues());
        }
        return columnas;
    }

    @Override
    public Collection<S> values() {
        Set<S> valores = new LinkedHashSet<>();
        for (Object v : this.plano) {
            if (v != null) {
                @SuppressWarnings("unchecked")
                S s = (S) v;
                valores.add(s);
            }
        }
        return valores;
    }

    @Override
    public Map<Comparable<?>, S> row(Property<?> fila) {
        throw noUsado("row");
    }

    @Override
    public Map<Property<?>, S> column(Comparable<?> columna) {
        throw noUsado("column");
    }

    @Override
    public Map<Property<?>, Map<Comparable<?>, S>> rowMap() {
        throw noUsado("rowMap");
    }

    @Override
    public Map<Comparable<?>, Map<Property<?>, S>> columnMap() {
        throw noUsado("columnMap");
    }

    @Override
    public S put(Property<?> fila, Comparable<?> columna, S valor) {
        throw noUsado("put");
    }

    @Override
    public void putAll(Table<? extends Property<?>, ? extends Comparable<?>, ? extends S> tabla) {
        throw noUsado("putAll");
    }

    @Override
    public S remove(Object fila, Object columna) {
        throw noUsado("remove");
    }

    @Override
    public void clear() {
        throw noUsado("clear");
    }

    private static UnsupportedOperationException noUsado(String metodo) {
        return new UnsupportedOperationException("VecinosCompactos." + metodo
                + ": solo se implementa lo que StateHolder usa (get/isEmpty)");
    }

    private static int indiceDeValor(Property<?> propiedad, Comparable<?> valor) {
        int j = 0;
        for (Comparable<?> posible : propiedad.getPossibleValues()) {
            if (posible.equals(valor)) {
                return j;
            }
            j++;
        }
        return -1;
    }
}
