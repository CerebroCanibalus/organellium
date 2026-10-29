// [DELTA] (2026-10-28) - Module: neoforge
//
// EL PRODUCTO "CONJUNTO DE BLOQUES": lo que un arbol ESCRIBE, separado de donde lo escribe.
//
// POR QUE EXISTE (A0 del plan `docs/plans/arboles-gpu.md`): un arbol cuesta 583 us y el 86 % es
// computo (RNG, recursion, Mth), no I/O — medido con dos memos que acertaron 48 % y 91,6 % y no
// movieron la fase. Para llevarlo a GPU hay que separar DOS cosas que vanilla tiene pegadas:
//
//     lo que el arbol CALCULA  (posicion, estado) x N     <- esto se puede paralelizar
//     donde se APLICA         setBlock en la region       <- esto se queda en CPU
//
// `ConjuntoBloques` es la primera mitad. Se llena desde un mixin en `WorldGenRegion.setBlock` cuando
// hay una captura abierta en este hilo, y luego se aplica.
//
// LA CLAVE DE ORDEN (mismo criterio que Polisoma): dos arboles pueden escribir el mismo bloque y
// vanilla deja ganar al ULTIMO. Guardar la clave permite resolver por maximo, que es una reduccion
// ASOCIATIVA: paralela y con el mismo resultado que el orden secuencial. Sin clave habria que aplicar
// en orden, o sea renunciar al paralelismo otra vez. (x_x)
//
// POR QUE THREAD-LOCAL: la captura la abre quien ejecuta el arbol, y hay varios hilos generando. Un
// campo estatico compartido mezclaria arboles de chunks distintos. (o_-)
//
// Kill switch: nadie captura si no se abre explicitamente (`abrir()`), asi que con el codigo apagado
// el mixin no tiene efecto. (^o^)
package team.visceral.organellium.worldgen.features;

import java.util.ArrayList;
import java.util.List;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;

public final class ConjuntoBloques {

    /** Un bloque a escribir, con su clave de orden (mayor = gana). (mu_mu) */
    public record Bloque(long pos, int clave, BlockState estado) {
    }

    private static final ThreadLocal<ConjuntoBloques> ACTUAL = new ThreadLocal<>();

    private final ArrayList<Bloque> bloques = new ArrayList<>(256);
    private int siguienteClave;

    private ConjuntoBloques() {
    }

    // ------------------------------------------------------------------
    // Ciclo de vida
    // ------------------------------------------------------------------

    /** Abre una captura en ESTE hilo. Devuelve el conjunto; al cerrar se aplica o se descarta. (^o^) */
    public static ConjuntoBloques abrir() {
        ConjuntoBloques c = new ConjuntoBloques();
        ACTUAL.set(c);
        return c;
    }

    /** La captura abierta en este hilo, o `null` si nadie esta capturando (camino normal). (o_-) */
    public static ConjuntoBloques actual() {
        return ACTUAL.get();
    }

    /** Cierra la captura del hilo. Hay que hacerlo SIEMPRE (finally) o el hilo se queda capturando. */
    public static void cerrar() {
        ACTUAL.remove();
    }

    // ------------------------------------------------------------------
    // Captura
    // ------------------------------------------------------------------

    /**
     * Anota una escritura. La clave crece con cada oferta DENTRO de esta captura, asi que el orden
     * de llamada queda grabado y luego se puede resolver por maximo.
     *
     * @return el estado que se debe devolver al llamador (el mismo que habria escrito). (o_-)
     */
    public BlockState ofrecer(BlockPos pos, BlockState estado) {
        this.bloques.add(new Bloque(pos.asLong(), this.siguienteClave++, estado));
        return estado;
    }

    public List<Bloque> bloques() {
        return this.bloques;
    }

    public int tam() {
        return this.bloques.size();
    }

    /**
     * Resuelve el conjunto a UN bloque por posicion, ganando la clave MAYOR. Es la reduccion
     * asociativa que permite paralelizar sin cambiar el resultado que daria el orden secuencial.
     * (mu_mu)
     */
    public List<Bloque> resolver() {
        if (this.bloques.size() <= 1) {
            return this.bloques;
        }
        java.util.HashMap<Long, Bloque> porPos = new java.util.HashMap<>(this.bloques.size() * 2);
        for (Bloque b : this.bloques) {
            Bloque previo = porPos.get(b.pos());
            if (previo == null || b.clave() > previo.clave()) {
                porPos.put(b.pos(), b);
            }
        }
        return new ArrayList<>(porPos.values());
    }

    public String resumen() {
        return "bloques=" + this.bloques.size() + " resueltos=" + resolver().size();
    }
}