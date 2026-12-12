// [DELTA] MEMORIA (2026-12-12) - Module: neoforge
//
// UN PREDICADO POR CONTENIDO, NO POR LECTURA.
//
// QUE PASA HOY: `KeyValueCondition.getBlockStatePredicate` crea un lambda NUEVO cada vez que un
// blockstate JSON dice `propiedad=valor`. El mismo `facing=north` aparece en cientos de JSONs y
// cada aparicion deja su lambda vivo dentro de los selectores del multipart. Medido en el cliente
// dev (histograma tras GC, solo vanilla): 194.375 instancias de `KeyValueCondition$$Lambda`.
// En un modpack eso se multiplica por el numero de blockstates.
//
// LA REGLA: la identidad del predicado es su CONTENIDO (propiedad, valor). Las propiedades son
// singletons del registro del bloque y los valores son constantes de la propiedad, asi que el
// interner es un mapa acotado (#propiedades x #valores) que vive lo que vive el juego. Un pack
// grande no lo hace crecer: solo lo hace crecer DISTINTO.
//
// La negacion (`!prop=valor`) tambien se interna por identidad del predicado original, para que
// `pred.negate()` no fabrique otra lambda por aparicion. (o_-)
//
// ASCII puro.
package team.visceral.organellium.render.model;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;

public final class InternerPredicados {

    /** Kill-switch: -Dorganellium.memoria.internar.predicados=false deja el lambda de vanilla. (o_-) */
    private static final boolean ACTIVO =
            Boolean.parseBoolean(System.getProperty("organellium.memoria.internar.predicados", "true"));

    /** propiedad (singleton) -> valor -> predicado. La propiedad manda por IDENTIDAD. (o_-) */
    private static final Map<Property<?>, Map<Comparable<?>, Predicate<BlockState>>> IGUALES = new IdentityHashMap<>();
    /** predicado original -> su negacion, por identidad. (o_-) */
    private static final Map<Predicate<BlockState>, Predicate<BlockState>> NEGADOS = new IdentityHashMap<>();

    private InternerPredicados() {
    }

    /**
     * El predicado de {@code propiedad == valor}, como el lambda de vanilla pero compartido.
     *
     * @return el predicado internado, o null si el valor no existe (el llamante conserva el suyo)
     */
    public static Predicate<BlockState> igual(Property<?> propiedad, String texto) {
        Optional<?> valor = propiedad.getValue(texto);
        return valor.isEmpty() ? null : igual(propiedad, (Comparable<?>) valor.get());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Predicate<BlockState> igual(Property<?> propiedad, Comparable<?> valor) {
        if (!ACTIVO) {
            return estado -> estado.getValue((Property) propiedad).equals(valor);
        }
        synchronized (IGUALES) {
            Map<Comparable<?>, Predicate<BlockState>> porValor =
                    IGUALES.computeIfAbsent(propiedad, p -> new HashMap<>());
            Predicate<BlockState> predicado = porValor.get(valor);
            if (predicado == null) {
                predicado = new IgualAEstado(propiedad, valor);
                porValor.put(valor, predicado);
            }
            return predicado;
        }
    }

    /** La negacion internada de un predicado (por identidad del original). (o_-) */
    public static Predicate<BlockState> negado(Predicate<BlockState> original) {
        if (!ACTIVO) {
            return original.negate();
        }
        synchronized (NEGADOS) {
            return NEGADOS.computeIfAbsent(original, NegadoDeEstado::new);
        }
    }

    /** Solo tests: cuantas piezas distintas hay vivas hoy. (o_-) */
    static int tamano() {
        synchronized (IGUALES) {
            synchronized (NEGADOS) {
                int n = NEGADOS.size();
                for (Map<Comparable<?>, Predicate<BlockState>> m : IGUALES.values()) {
                    n += m.size();
                }
                return n;
            }
        }
    }

    /** Solo tests: vacia el interner (el estado es estatico). (o_-) */
    static void reiniciar() {
        synchronized (IGUALES) {
            synchronized (NEGADOS) {
                IGUALES.clear();
                NEGADOS.clear();
            }
        }
    }

    /** {@code estado.getValue(propiedad).equals(valor)}: la MISMA expresion que el lambda de vanilla. (o_-) */
    private record IgualAEstado(Property<?> propiedad, Comparable<?> valor) implements Predicate<BlockState> {
        @Override
        @SuppressWarnings({"unchecked", "rawtypes"})
        public boolean test(BlockState estado) {
            return estado.getValue((Property) propiedad).equals(valor);
        }
    }

    /** La negacion de un predicado internado, sin fabricar una lambda por aparicion. (o_-) */
    private record NegadoDeEstado(Predicate<BlockState> original) implements Predicate<BlockState> {
        @Override
        public boolean test(BlockState estado) {
            return !original.test(estado);
        }
    }
}
