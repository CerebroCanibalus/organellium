// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E3 - INDICE DE STARTS POR CHUNK. La pieza que hace que REFERENCES deje de esperar.
//
// POR QUE HACE FALTA UN INDICE Y NO BASTA EL PRODUCTO DE E2:
// `ChunkGenerator.createReferences` no filtra por posicion: filtra por
// `structurestart.getBoundingBox().intersects(...)`. La caja sale de las PIEZAS, o sea
// que el dato necesario es el `StructureStart` real (que vanilla ya produjo en la fase
// anterior), no la posicion candidata. Lo que sobra no es el dato: es el
// `WorldGenRegion.getChunk(..)` con el que vanilla lo busca.
//
// Asi que este indice guarda el start REAL en cuanto `STRUCTURE_STARTS` termina para
// ese chunk, y `createReferences` lo lee de un array. Si el halo no esta completo, el
// consumidor DELEGA en vanilla: nunca se inventa una referencia. (mu_mu)
//
// COTA: el indice se vacia al pasar de `organellium.estructuras.indice.max` entradas.
// Vaciar es SEGURO por construccion: el que no encuentra el halo se cae a CPU.
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public final class EstructurasIndice {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    /** Un start y el chunk EN EL QUE ESTA guardado (vanilla referencia con ese long, no con el del start). */
    public record Entrada(StructureStart start, long chunk) {
    }

    private static final ConcurrentHashMap<ResourceKey<Level>, EstructurasIndice> POR_NIVEL =
            new ConcurrentHashMap<>();

    private final ConcurrentHashMap<Long, Entrada[]> porChunk = new ConcurrentHashMap<>();
    private final AtomicInteger entradas = new AtomicInteger();
    private final AtomicInteger vaciados = new AtomicInteger();
    private final AtomicInteger registros = new AtomicInteger();
    /** Chunks que la sombra no pudo producir y quedaron como VACIO (deuda visible, no silenciosa). */
    private final AtomicInteger faltantes = new AtomicInteger();

    private EstructurasIndice() {
    }

    public static EstructurasIndice de(ServerLevel nivel) {
        return POR_NIVEL.computeIfAbsent(nivel.dimension(), k -> new EstructurasIndice());
    }

    public static EstructurasIndice siExiste(ServerLevel nivel) {
        return POR_NIVEL.get(nivel.dimension());
    }

    public static void limpiar() {
        POR_NIVEL.clear();
    }

    public int registros() {
        return this.registros.get();
    }

    public int vaciados() {
        return this.vaciados.get();
    }

    /** Ya se anoto este chunk? (producido, aunque sea SIN starts). Es la pregunta que hace el
     *  sombreado para saber que huecos le quedan por cubrir. (o_-) */
    public boolean cubierto(int x, int z) {
        return this.porChunk.containsKey(net.minecraft.world.level.ChunkPos.asLong(x, z));
    }

    /** Las entradas de UN chunk (posiblemente vacias), o `null` si no esta cubierto. (o_-) */
    public Entrada[] del(long chunk) {
        return this.porChunk.get(chunk);
    }

    /** La PRIMERA posicion que falta del cuadrado, empaquetada; `Long.MIN_VALUE` si no falta
     *  ninguna. Existe para que un fallo diga DONDE, en vez de "declino" a secas. (x_x) */
    public long primeraFalta(int centroX, int centroZ, int radio) {
        for (int x = centroX - radio; x <= centroX + radio; x++) {
            for (int z = centroZ - radio; z <= centroZ + radio; z++) {
                if (!this.porChunk.containsKey(net.minecraft.world.level.ChunkPos.asLong(x, z))) {
                    return net.minecraft.world.level.ChunkPos.asLong(x, z);
                }
            }
        }
        return Long.MIN_VALUE;
    }

    /**
     * [DELTA] (2026-10-28) Anota un chunk como "producido SIN starts" cuando la sombra fallo.
     *
     * <p>POR QUE EXISTE: si el sombreado no puede producir un vecino (p. ej. un jigsaw cuya
     * plantilla aun no esta cargada => `FrontAndTop` con `top` nulo), el indice queda incompleto y
     * el chunk DECLINA, y declinar sin candado MATA la corrida entera. Con esto la corrida sigue y
     * la perdida se declara como numero (`faltantes`), que es infinitamente mas util que un cero.</p>
     *
     * <p>COSTE DECLARADO: ese vecino pierde sus references (una estructura puede faltar en la
     * frontera). Es deuda VISIBLE, no silenciosa: se cuenta y se publica. (x_x)</p>
     */
    public void registrarVacio(int x, int z) {
        if (this.porChunk.putIfAbsent(net.minecraft.world.level.ChunkPos.asLong(x, z), VACIO) == null) {
            this.entradas.incrementAndGet();
            this.faltantes.incrementAndGet();
        }
    }

    /** Chunks que la sombra NO pudo producir y se anotaron vacios. Si sube, hay estructuras
     *  perdiendose en la frontera. (x_x) */
    public int faltantes() {
        return this.faltantes.get();
    }

    /**
     * Anota el resultado de STRUCTURE_STARTS para ese chunk. Se guarda un array (posiblemente
     * vacio) para distinguir "producido y sin starts" de "no producido", que es la unica
     * diferencia que importa para decidir si se puede leer el halo. (o_-)
     */
    public void registrar(ChunkAccess chunk) {
        registrarEntradas(chunk.getPos().toLong(), entradasDe(chunk));
    }

    /** Las entradas de un chunk, tal cual, SIN tocar el indice: lo que el producto publica. (o_-) */
    public static Entrada[] entradasDe(ChunkAccess chunk) {
        Map<Structure, StructureStart> starts = chunk.getAllStarts();
        if (starts.isEmpty()) {
            return VACIO;
        }
        Entrada[] copia = new Entrada[starts.size()];
        int i = 0;
        long llave = chunk.getPos().toLong();
        for (StructureStart start : starts.values()) {
            copia[i++] = new Entrada(start, llave);
        }
        return copia;
    }

    /** Publica las entradas de una posicion en el indice (idempotente: gana la primera). (o_-) */
    public void registrarEntradas(long clave, Entrada[] entradas) {
        if (this.porChunk.put(clave, entradas) == null) {
            int total = this.entradas.incrementAndGet();
            this.registros.incrementAndGet();
            if (total > EstructurasFlags.indiceMax()) {
                this.porChunk.clear();
                this.entradas.set(0);
                this.vaciados.incrementAndGet();
                if (this.vaciados.get() <= 3) {
                    LOGGER.info("[refs] indice vaciado por cota ({} entradas, max={})",
                            total, EstructurasFlags.indiceMax());
                }
            }
        }
    }

    private static final Entrada[] VACIO = new Entrada[0];

    /**
     * El vecindario completo, o `null` si FALTA alguno de los chunks del cuadrado.
     * `null` no es un error: es la senal de "aqui hay que usar vanilla". (x_x)
     */
    public Entrada[] vecindario(int centroX, int centroZ, int radio) {
        java.util.ArrayList<Entrada> lista = new java.util.ArrayList<>(16);
        for (int x = centroX - radio; x <= centroX + radio; x++) {
            for (int z = centroZ - radio; z <= centroZ + radio; z++) {
                Entrada[] delChunk = this.porChunk.get(net.minecraft.world.level.ChunkPos.asLong(x, z));
                if (delChunk == null) {
                    return null;
                }
                if (delChunk.length > 0) {
                    for (Entrada e : delChunk) {
                        lista.add(e);
                    }
                }
            }
        }
        return lista.toArray(new Entrada[0]);
    }

    public String describe() {
        return "chunks=" + this.entradas.get() + " registros=" + this.registros.get()
                + " vaciados=" + this.vaciados.get() + " faltantes=" + this.faltantes.get();
    }

    /** Solo para el log de arranque: confirma que el indice existe y que dimension. */
    public static String resumen(ServerLevel nivel) {
        EstructurasIndice i = siExiste(nivel);
        return i == null ? "indice=ausente" : "indice=" + i.describe();
    }
}