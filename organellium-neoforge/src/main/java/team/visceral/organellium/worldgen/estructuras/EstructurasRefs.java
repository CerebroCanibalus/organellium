// [DELTA] Campana "Lenin hoy" (2026-10-28) - Module: neoforge
//
// E3 - REFERENCES DESDE EL INDICE. Aqui es donde desaparece el 74 % de la pared.
//
// VANILLA (ChunkStatusTasks.generateStructureReferences):
//   WorldGenRegion region = new WorldGenRegion(level, cache, step, chunk);
//   generator.createReferences(region, structureManager.forWorldGenRegion(region), chunk);
// y dentro, `region.getChunk(x,z)` para los 289 chunks del cuadrado. Ese getChunk es el
// que aparca el hilo en `getChunkIfPresentUnchecked` esperando vecinos.
//
// AQUI:
//   si el indice tiene los 289 -> se recorren los starts ya producidos y se escribe la
//   referencia con `chunk.addReferenceForStructure(structure, chunkLong)`, que es
//   EXACTAMENTE lo que hace vanilla. Cero WorldGenRegion, cero getChunk, cero espera.
//   si falta alguno -> se delega en vanilla (no se inventa nada).
//
// El test de interseccion se copia literal: `start.getBoundingBox().intersects(minX, minZ,
// minX+15, minZ+15)` con `StructureStart.isValid()` delante. `DebugPackets.sendStructurePacket`
// NO se replica porque en 1.21.1 su cuerpo esta VACIO (verificado en el extracto). (mu_mu)
package team.visceral.organellium.worldgen.estructuras;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.concurrent.atomic.AtomicLong;

public final class EstructurasRefs {

    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/Estructuras");

    /** Radio del cuadrado que recorre vanilla (`int i = 8`). */
    public static final int RADIO = 8;

    private static final AtomicLong GPU = new AtomicLong();
    private static final AtomicLong CPU = new AtomicLong();
    private static final AtomicLong REFERENCIAS = new AtomicLong();
    private static final AtomicLong NS_GPU = new AtomicLong();
    private static final AtomicLong NS_CPU = new AtomicLong();

    private static final ThreadLocal<long[]> MEDICION = ThreadLocal.withInitial(() -> new long[]{0L});

    private EstructurasRefs() {
    }

    /** Arranca el cronometro del intento (sonda propia, coste 1 nanoTime). (o_-) */
    public static void marcar() {
        if (EstructurasFlags.refsProbe() || EstructurasFlags.gpuRefs()) {
            MEDICION.get()[0] = System.nanoTime();
        }
    }

    /**
     * @return true si el chunk ya tiene todas sus referencias escritas y el llamador
     *         puede devolver `completedFuture(chunk)` sin tocar vanilla. (^o^)
     */
    public static boolean intentar(ServerLevel nivel, ChunkAccess chunk) {
        if (!EstructurasFlags.gpuRefs()) {
            return false;
        }
        EstructurasIndice indice = EstructurasIndice.de(nivel);
        int cx = chunk.getPos().x;
        int cz = chunk.getPos().z;
        EstructurasIndice.Entrada[] ventana = indice.vecindario(cx, cz, RADIO);
        if (ventana == null) {
            return false;
        }
        int minX = chunk.getPos().getMinBlockX();
        int minZ = chunk.getPos().getMinBlockZ();
        int maxX = minX + 15;
        int maxZ = minZ + 15;
        int escritas = 0;
        for (EstructurasIndice.Entrada entrada : ventana) {
            StructureStart start = entrada.start();
            if (start == null || !start.isValid()) {
                continue;
            }
            if (start.getBoundingBox().intersects(minX, minZ, maxX, maxZ)) {
                chunk.addReferenceForStructure(start.getStructure(), entrada.chunk());
                escritas++;
            }
        }
        REFERENCIAS.addAndGet(escritas);
        return true;
    }

    /** Cierra el cronometro y publica. `viaGpu` decide en que cubeta cae. (o_-) */
    public static void cerrar(boolean viaGpu) {
        boolean sonda = EstructurasFlags.refsProbe() || EstructurasFlags.gpuRefs();
        long t0 = sonda ? MEDICION.get()[0] : 0L;
        if (t0 == 0L) {
            return;
        }
        MEDICION.get()[0] = 0L;
        long ns = System.nanoTime() - t0;
        if (viaGpu) {
            long n = GPU.incrementAndGet();
            NS_GPU.addAndGet(ns);
            if (n % 512 == 0) {
                publicar();
            }
        } else {
            long n = CPU.incrementAndGet();
            NS_CPU.addAndGet(ns);
            if (n % 512 == 0) {
                publicar();
            }
        }
    }

    public static void publicar() {
        long g = GPU.get();
        long c = CPU.get();
        LOGGER.info("[refs] gpu={} cpu={} refs={} espera_ms={} refs_ms={}",
                g, c, REFERENCIAS.get(),
                c == 0 ? -1.0 : (NS_CPU.get() / 1_000_000.0) / c,
                g == 0 ? -1.0 : (NS_GPU.get() / 1_000_000.0) / g);
    }

    /** Anota el resultado de STRUCTURE_STARTS. Sin bandera no hace nada. (x_x) */
    public static void anotar(ServerLevel nivel, ChunkAccess chunk) {
        if (!EstructurasFlags.gpuRefs()) {
            return;
        }
        EstructurasIndice.de(nivel).registrar(chunk);
    }
}