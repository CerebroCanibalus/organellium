// [DELTA] (2026-10-28) - Module: neoforge
//
// EL CONTRATO QUE FALTABA: cubrir el hueco en vez de declinar.
//
// POR QUE EXISTE ESTE FICHERO (medido, no supuesto):
//   Con el candado `SS @ 8` puesto, `EstructurasRefs` puede permitirse DECLINAR: si al indice le
//   falta un vecino, delega en vanilla y vanilla construye un `WorldGenRegion` que ya tiene a esos
//   vecinos porque la piramide se los pidio. Con el candado FUERA (piramide.ss8=false) eso es
//   suicida: los vecinos no se crean nunca y `WorldGenRegion.getChunk` lanza
//       IllegalStateException: Requested chunk unavailable during world generation
//   (corrida G3: atasco al 0 %). O sea: el fallback "que lo haga vanilla" esta programado para el
//   mundo viejo y en el nuevo MATA.
//
// LA SALIDA, y es la que encaja con todo lo medido hoy: **E3 no necesita el chunk del vecino,
// necesita sus STARTS**. Y los starts son funcion PURA de (seed, chunkPos) + bioma:
//   - el RNG se siembra con `setLargeFeatureWithSalt(seed, gridX, gridZ, salt)`  (WorldgenRandom)
//   - la altura sale de `chunkGenerator.getFirstOccupiedHeight(..., randomState)`  (Structure.java
//     getCornerHeights), o sea del RUIDO, NO del heightmap del chunk  => un ProtoChunk vacio sirve
//   - el bioma sale de `chunkGenerator.getBiomeSource().getNoiseBiome(...)`      (Structure.isValidBiome)
// Verificado en el extracto el 28/10. Y verificado en device: `EstructurasLcg` da difs=0 en 105.625
// posiciones contra vanilla.
//
// Por tanto el hueco se CUBRE calculando los starts en un `ProtoChunk` desacoplado: sin ChunkMap,
// sin ticket, sin espera y sin bloquear un hilo de la casa (landmine 20). El indice no inventa
// informacion: la CALCULA, que es distinto.
//
// LO QUE NO HACE: no pide chunks al mundo. Pedirlos bloquearia el hilo de la bomba esperando trabajo
// que puede necesitar el hilo principal, y ademas crearia 1.312 chunks solo para leer 4 enteros.
//
// Kill switch: -Dorganellium.estructuras.refs.sombra=true (default OFF: el camino es el viejo). (^o^)
package team.visceral.organellium.worldgen.estructuras;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class EstructurasSombra {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    private static final LongAdder PRODUCIDAS = new LongAdder();
    private static final LongAdder ERRORES = new LongAdder();
    private static final LongAdder NANOS = new LongAdder();
    private static final AtomicInteger AVISOS = new AtomicInteger();

    /** Cada cuantas sombras se publica una linea (prueba de trabajo, no de aplicacion). (o_-) */
    private static final long AVISO_CADA = 256L;

    private EstructurasSombra() {
    }

    /**
     * Rellena el indice para TODO el cuadrado que falte. Devuelve cuantas produjo.
     *
     * <p>No lanza: si un chunk falla, se cuenta y se sigue. El llamador volvera a pedir el
     * vecindario y, si aun falta algo, declinara como antes. (x_x)</p>
     */
    public static int cubrir(ServerLevel nivel, EstructurasIndice indice,
                             int centroX, int centroZ, int radio) {
        return cubrirTira(nivel, indice, centroX - radio, centroX + radio, centroZ - radio, centroZ + radio);
    }

    /**
     * [DELTA] (2026-10-28) PRE-PASE POR AREA: llena el indice en HILOS PROPIOS, por delante de la ola.
     *
     * <p>POR QUE: medido en el gate r16 — con el sombreado por chunk, `STRUCTURE_REFERENCES` pasaba
     * de 0,122 a **19,847 ms** por chunk (163x, 55,8 % de todo el trabajo), porque cada chunk nuevo
     * aportaba ~17 posiciones y las pagaba EN EL CAMINO CRITICO. El total de producciones no cambia
     * (~2.400 para un pregen r16): lo que cambia es DONDE se paga.</p>
     *
     * <p>Se lanza UNA vez (Atomico) desde la primera peticion y cubre un cuadrado de
     * `organellium.estructuras.sombra.radio` (default 24 = area r16 + halo) repartido en tiras entre
     * 4 hilos daemon. El que pide sigue teniendo su `cubrir` local como red de seguridad: si el
     * pre-pase no ha llegado, produce lo suyo y no espera a nadie. (^o^)</p>
     */
    public static void prefill(ServerLevel nivel, EstructurasIndice indice, int centroX, int centroZ) {
        if (!PREFILL.compareAndSet(false, true)) {
            return;
        }
        int radio = Math.max(8, Integer.getInteger("organellium.estructuras.sombra.radio", 24));
        int hilos = Math.max(1, Math.min(6, Integer.getInteger("organellium.estructuras.sombra.hilos", 4)));
        int ancho = 2 * radio + 1;
        for (int i = 0; i < hilos; i++) {
            final int desde = centroX - radio + (int) ((long) ancho * i / hilos);
            final int hasta = centroX - radio + (int) ((long) ancho * (i + 1) / hilos) - 1;
            HILOS.submit(() -> {
                try {
                    cubrirTira(nivel, indice, desde, hasta, centroZ - radio, centroZ + radio);
                } catch (Throwable ex) {
                    ERRORES.increment();
                }
            });
        }
        LOGGER.info("[refs] PREPASE lanzado: radio={} hilos={} centro=({},{})", radio, hilos, centroX, centroZ);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean PREFILL =
            new java.util.concurrent.atomic.AtomicBoolean();

    private static final AtomicInteger NOMBRE = new AtomicInteger();

    /** Posiciones que alguien esta produciendo AHORA (reclamacion: una produccion por posicion). */
    private static final java.util.Set<Long> EN_CURSO =
            java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static final java.util.concurrent.ExecutorService HILOS =
            java.util.concurrent.Executors.newFixedThreadPool(4, r -> {
                Thread t = new Thread(r, "organellium-sombra-" + NOMBRE.incrementAndGet());
                t.setDaemon(true);
                return t;
            });

    /** Una tira del cuadrado: `x` en [desdeX, hastaX] y `z` en [desdeZ, hastaZ]. (o_-) */
    private static int cubrirTira(ServerLevel nivel, EstructurasIndice indice,
                                  int desdeX, int hastaX, int desdeZ, int hastaZ) {
        ChunkGenerator generador;
        try {
            generador = nivel.getChunkSource().getGenerator();
        } catch (Throwable ex) {
            ERRORES.increment();
            return 0;
        }
        int hechas = 0;
        long t0 = System.nanoTime();
        for (int x = desdeX; x <= hastaX; x++) {
            for (int z = desdeZ; z <= hastaZ; z++) {
                long clave = net.minecraft.world.level.ChunkPos.asLong(x, z);
                if (indice.cubierto(x, z)) {
                    continue;
                }
                // [DELTA] (2026-10-28) RECLAMACION: el pre-pase (4 hilos) y el `cubrir` local pueden
                // ver la misma posicion sin cubrir y producirla LOS DOS. Medido en G19: eso subio
                // `STRUCTURE_REFERENCES` de 0,804 a 2,111 ms. Con el set de "en curso" cada posicion
                // se produce UNA vez y el que llega segundo se va sin esperar. (x_x)
                if (!EN_CURSO.add(clave)) {
                    continue;
                }
                try {
                    if (!indice.cubierto(x, z) && producir(nivel, generador, indice, x, z)) {
                        hechas++;
                    }
                } finally {
                    EN_CURSO.remove(clave);
                }
            }
        }
        NANOS.add(System.nanoTime() - t0);
        long total = PRODUCIDAS.sum() + hechas;
        PRODUCIDAS.add(hechas);
        if (hechas > 0 && total / AVISO_CADA != (total - hechas) / AVISO_CADA) {
            if (AVISOS.incrementAndGet() <= 8) {
                LOGGER.info("[refs] SOMBRA producidas={} errores={} ms={} (tira x={}..{})",
                        total, ERRORES.sum(), ms(), desdeX, hastaX);
            }
        }
        return hechas;
    }

    /**
     * Un chunk, desacoplado: `ProtoChunk` local + `createStructures` + registrar en el indice.
     *
     * <p>La firma de `createStructures` esta verificada en el extracto:
     * `(RegistryAccess, ChunkGeneratorStructureState, StructureManager, ChunkAccess,
     * StructureTemplateManager)`. El quinto es el de PLANTILLAS, no el de estructuras: por eso sale
     * de `getServer().getStructureManager()`. (mu_mu)</p>
     */
    private static boolean producir(ServerLevel nivel, ChunkGenerator generador,
                                    EstructurasIndice indice, int x, int z) {
        try {
            ProtoChunk proto = new ProtoChunk(new ChunkPos(x, z), UpgradeData.EMPTY, nivel,
                    nivel.registryAccess().registryOrThrow(Registries.BIOME), null);
            generador.createStructures(
                    nivel.registryAccess(),
                    nivel.getChunkSource().getGeneratorState(),
                    nivel.structureManager(),
                    proto,
                    nivel.getServer().getStructureManager());
            indice.registrar(proto);
            return true;
        } catch (Throwable ex) {
            ERRORES.increment();
            // SE ANOTA VACIO: si no, el indice queda incompleto, el chunk declina y declinar sin
            // candado mata la corrida entera (medido dos veces). La perdida se DECLARA como numero.
            indice.registrarVacio(x, z);
            if (AVISOS.incrementAndGet() <= 3) {
                // CON TRAZA, no con toString(): un NPE de una linea no dice donde, y ya nos costo una
                // corrida entera no poder verlo. Solo las 3 primeras para no inundar. (x_x)
                LOGGER.warn("[refs] SOMBRA fallo en ({},{}) => anotado VACIO", x, z, ex);
            }
            return false;
        }
    }

    private static String ms() {
        return String.format(Locale.ROOT, "%.1f", NANOS.sum() / 1.0e6);
    }

    public static String resumen() {
        return "producidas=" + PRODUCIDAS.sum() + " errores=" + ERRORES.sum() + " ms=" + ms();
    }
}