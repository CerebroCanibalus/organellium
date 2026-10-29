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
import net.minecraft.world.level.levelgen.structure.Structure;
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
    /** Limita los avisos de "falta un chunk" (un mundo roto escupiria miles). (x_x) */
    private static final java.util.concurrent.atomic.AtomicInteger FALTA_AVISADA =
            new java.util.concurrent.atomic.AtomicInteger();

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
            // [DELTA] (2026-10-28) EL CONTRATO NUEVO. Declinar (devolver false) delega en vanilla, y
            // vanilla construye un WorldGenRegion que EXIGE a los vecinos: sin el candado `SS @ 8`
            // esos vecinos no existen y `getChunk` lanza IllegalStateException (medido: atasco al
            // 0 %). Con `refs.sombra` el hueco se CUBRE calculando los starts en un ProtoChunk
            // desacoplado; el indice no inventa, CALCULA (los starts son puros). (x_x)
            if (!EstructurasFlags.refsSombra()) {
                return false;
            }
            // [DELTA] (2026-10-28) Adelantar produccion. Seguro AHORA porque hay un dueño por
            // posicion: el prefetch y SR se reparten las posiciones en vez de duplicarlas. (^o^)
            StartsProducto.prefetch(nivel, cx, cz);
            // [DELTA] (2026-10-28) PRODUCTOR UNICO: se PIDE cada posicion que falte. El primero que
            // la pida la produce; los demas esperan su futuro. Ni pre-pase, ni reclamacion, ni red
            // local: una produccion por posicion y para siempre. (mu_mu)
            for (int vx = cx - RADIO; vx <= cx + RADIO; vx++) {
                for (int vz = cz - RADIO; vz <= cz + RADIO; vz++) {
                    if (!indice.cubierto(vx, vz)) {
                        StartsProducto.obtener(nivel, vx, vz);
                    }
                }
            }
            ventana = indice.vecindario(cx, cz, RADIO);
            if (ventana == null) {
                // Declinar aqui es lo que mata (vanilla pedira los vecinos y no estan). Si pasa,
                // hay que saber DONDE: sin esto el sintoma es "declino" y no se puede depurar. (x_x)
                long falta = indice.primeraFalta(cx, cz, RADIO);
                if (falta != Long.MIN_VALUE && FALTA_AVISADA.getAndIncrement() < 5) {
                    LOGGER.warn("[refs] FALTA el chunk ({},{}) en el vecindario de ({},{}) tras cubrir"
                                    + " => se declina en este chunk",
                            net.minecraft.world.level.ChunkPos.getX(falta),
                            net.minecraft.world.level.ChunkPos.getZ(falta), cx, cz);
                }
                return false;
            }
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

    /**
     * [DELTA] (2026-10-28) LOS STARTS DE LAS REFERENCIAS, desde el INDICE.
     *
     * <p>PARA QUE: `StructureManager.fillStartsForStructure` (que llama `applyBiomeDecoration`, o sea
     * FEATURES) hace, por cada referencia, `this.level.getChunk(x, z, ChunkStatus.STRUCTURE_STARTS)`.
     * O sea: exige el SS del chunk REFERENCIADO, en medio de FEATURES. Con el candado puesto existen;
     * sin el, no, y lanza (con su CrashReport + WMI de ~3 s).</p>
     *
     * <p>Y los starts ya los tenemos: son lo que produce el sombreado y lo que ya sirve SR. Esto es el
     * MISMO patron que SR: sustituir una lectura de vecino por una consulta al producto.</p>
     *
     * @return la lista resuelta, o `null` si a alguna referencia le falta el indice (=> que decida
     *         vanilla, nunca se inventa un start). (mu_mu)
     */
    public static java.util.List<StructureStart> startsDeRefs(ServerLevel nivel,
                                                              Structure estructura,
                                                              it.unimi.dsi.fastutil.longs.LongSet refs) {
        EstructurasIndice indice = EstructurasIndice.siExiste(nivel);
        if (indice == null) {
            return null;
        }
        java.util.List<StructureStart> salida = new java.util.ArrayList<>(refs.size());
        for (long ref : refs) {
            EstructurasIndice.Entrada[] delChunk = indice.del(ref);
            if (delChunk == null) {
                // PRODUCIR, NO DELEGAR.
                //
                // Delegar (devolver null) acaba en `fillStartsForStructure` de vanilla pidiendo
                // `getChunk(x, z, STRUCTURE_STARTS)`, y con el candado relajado a `EMPTY @ 8` eso
                // LANZA: `IllegalStateException` envuelta en `CrashReport`, que construye un informe
                // con consulta WMI al hardware (~3 s) y deja la cadena huerfana. Medido en G15/G16.
                //
                // El contrato bueno de un producto es "lo produce quien lo pide", no "lo pide a
                // vanilla", porque vanilla ES el codigo que asume el candado. (x_x)
                StartsProducto.obtener(nivel, net.minecraft.world.level.ChunkPos.getX(ref),
                        net.minecraft.world.level.ChunkPos.getZ(ref));
                delChunk = indice.del(ref);
                if (delChunk == null) {
                    return null; // fallo real de produccion: aqui SI se delega
                }
            }
            for (EstructurasIndice.Entrada e : delChunk) {
                if (e.start().getStructure() == estructura && e.start().isValid()) {
                    salida.add(e.start());
                    break;
                }
            }
        }
        return salida;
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
        EstructurasIndice indice = EstructurasIndice.de(nivel);
        // [DELTA] (2026-10-28) PUBLICAR, no solo registrar: el SS real de este chunk pasa a ser el
        // producto que sirve a sus 289 consumidores. Es lo que elimina el desperdicio de producir en
        // sombra lo que vanilla ya calculo. (^o^)
        StartsProducto.publicar(nivel, chunk.getPos(), EstructurasIndice.entradasDe(chunk));
    }
}