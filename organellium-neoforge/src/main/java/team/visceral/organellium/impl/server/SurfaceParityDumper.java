// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.impl.server;

import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedWriter;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.concurrent.CompletableFuture;

/**
 * Comparador de paridad de chunks (P1 SUPERFICIE, plan de operaciones 2026-08-22).
 *
 * <p><b>Por qué existe</b>: las optimizaciones de SurfaceSystem (I1-I4) pueden
 * romper la paridad de forma SILENCIOSA — superficies incorrectas sin crash.
 * Este dumper convierte ese riesgo en un test binario: dos vuelos con la misma
 * seed (convención: 1024) deben producir chunks byte-idénticos post-SURFACE.</p>
 *
 * <p><b>Mecanismo</b>: cuando {@code ChunkStep.apply} retorna para la fase SURFACE,
 * se adjunta un listener al future y, al completarse, se calcula un digest FNV-1a
 * 64-bit por sección (sobre los IDs de {@link Block#BLOCK_STATE_REGISTRY}) + un
 * digest global del chunk. Una línea por chunk en un archivo de texto plano.</p>
 *
 * <p><b>Protocolo A/B</b>:
 * <ol>
 *   <li>Control: vuelo OFF vs OFF → 0 mismatches (valida el harness y la
 *       determinismo vanilla con threading).</li>
 *   <li>Experimento: OFF vs ON → cualquier mismatch = regresión de paridad.</li>
 * </ol>
 * Comparar con {@code scripts\compare-parity.ps1 -A <dump1> -B <dump2>}.</p>
 *
 * <p>Activación: {@code -Dorganellium.parity.dump=true}
 * (+ {@code -Dorganellium.parity.label=A|B}, ruta absoluta vía Gradle).
 * Costo cuando está apagado: una lectura de boolean estático. Cuando está
 * encendido: ~98K lookups de paleta por chunk (~0.5ms) — SOLO diagnóstico.</p>
 */
public final class SurfaceParityDumper {
    private static final Logger LOGGER = LoggerFactory.getLogger("Organellium/ParityDumper");
    private static final SurfaceParityDumper INSTANCE = new SurfaceParityDumper();

    /** Fast path: leído en cada RETURN de ChunkStep.apply — debe ser barato. */
    public static final boolean ENABLED = Boolean.getBoolean("organellium.parity.dump");

    /**
     * Fase objetivo del snapshot. FULL por defecto: en ese punto todos los
     * features del vecindario ya escribieron (el bleed entre chunks está
     * resuelto) y aún no empieza la simulación del chunk. Veredicto del
     * control 2026-08-22: ni SURFACE ni FEATURES dan snapshots comparables
     * entre vuelos (escrituras tardías de vecinos).
     */
    private static final String TARGET_PHASE =
            System.getProperty("organellium.parity.phase", "FULL")
                    .toUpperCase(java.util.Locale.ROOT);

    private static final String OUT_PROP = "organellium.parity.out";
    private static final String LABEL_PROP = "organellium.parity.label";

    private final Object lock = new Object();
    private BufferedWriter writer;
    private long recorded;
    /**
     * P6 (2026-10-05): close() es definitivo. Sin esta bandera, un registro TARDIO (future de
     * FULL completandose tras close) re-abria el writer con TRUNCATE_EXISTING y BORRABA el
     * dump completo. Ahora los registros tardios se descartan (cola perdida, consistente con
     * un kill; compare-parity solo compara claves comunes).
     */
    private boolean closed;

    private SurfaceParityDumper() {
    }

    public static SurfaceParityDumper getInstance() {
        return INSTANCE;
    }

    /**
     * Llamado desde ChunkStepMixin en el RETURN de apply(). Adjunta el listener
     * al future real (el cuerpo ejecutado — bajo threading ON esto corre en el
     * worker tras la re-invocación real: exactamente UN retorno real
     * por chunk por fase, con threading ON u OFF).
     *
     * <p>Lección del primer control (2026-08-22): registrar en SURFACE da 42.5%
     * de falsos mismatches — los FEATURES de vecinos escriben bloques DESPUÉS
     * en el chunk ya registrado (copas de árboles cruzan bordes) y el orden de
     * ejecución varía entre vuelos. FEATURES es la ÚLTIMA fase que escribe
     * bloques → snapshot estable ahí.</p>
     */
    public void onPhaseReturn(String phase, CompletableFuture<ChunkAccess> future) {
        if (!ENABLED || !TARGET_PHASE.equals(phase) || future == null) {
            return;
        }
        try {
            future.thenAccept(this::record);
        } catch (Throwable t) {
            LOGGER.error("[Parity] no se pudo adjuntar listener: {}", t.toString());
        }
    }

    private void record(ChunkAccess chunk) {
        try {
            long[] sectionHashes = digestSections(chunk);
            long global = 0xcbf29ce484222325L;
            for (long h : sectionHashes) {
                global ^= h;
                global *= 0x100000001b3L;
            }
            append(chunk.getPos().x, chunk.getPos().z, global, sectionHashes);
        } catch (Throwable t) {
            LOGGER.error("[Parity] fallo registrando chunk {}: {}", chunk.getPos(), t.toString());
        }
    }

    /**
     * FNV-1a 64-bit por sección sobre IDs de estado de bloque (orden Y→Z→X fijo).
     * Secciones air-only → hash 0 (el ID 0 es air; un chunk todo-air da 0 igualmente).
     */
    private static long[] digestSections(ChunkAccess chunk) {
        LevelChunkSection[] sections = chunk.getSections();
        long[] hashes = new long[sections.length];
        for (int s = 0; s < sections.length; s++) {
            LevelChunkSection sec = sections[s];
            if (sec == null || sec.hasOnlyAir()) {
                continue;
            }
            long h = 0xcbf29ce484222325L;
            for (int y = 0; y < 16; y++) {
                for (int z = 0; z < 16; z++) {
                    for (int x = 0; x < 16; x++) {
                        BlockState st = sec.getBlockState(x, y, z);
                        h ^= Block.BLOCK_STATE_REGISTRY.getId(st);
                        h *= 0x100000001b3L;
                    }
                }
            }
            hashes[s] = h;
        }
        return hashes;
    }

    /** Formato: {@code x z global sec0 sec1 ... secN}. Thread-safe (workers concurrentes). */
    private void append(int x, int z, long global, long[] sectionHashes) {
        synchronized (lock) {
            if (closed) {
                return; // P6: cerrado = cerrado; NUNCA re-abrir (TRUNCATE_EXISTING borraria todo).
            }
            try {
                if (writer == null) {
                    Path path = Path.of(System.getProperty(OUT_PROP, "build/parity-" + label() + ".txt"));
                    Files.createDirectories(path.toAbsolutePath().getParent());
                    writer = Files.newBufferedWriter(path.toAbsolutePath(), StandardCharsets.UTF_8,
                            StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
                    writer.write("# organellium parity dump label=" + label()
                            + " format=x z global sec* created=" + java.time.Instant.now());
                    writer.newLine();
                    LOGGER.info("[Parity] dump iniciado → {} (label={})", path.toAbsolutePath(), label());
                }
                StringBuilder sb = new StringBuilder(64 + sectionHashes.length * 18);
                sb.append(x).append(' ').append(z).append(' ').append(global);
                for (long h : sectionHashes) {
                    sb.append(' ').append(h);
                }
                writer.write(sb.toString());
                writer.newLine();
                recorded++;
                if (recorded % 500 == 0) {
                    writer.flush();
                    LOGGER.info("[Parity] {} chunks registrados", recorded);
                }
            } catch (IOException e) {
                LOGGER.error("[Parity] error de E/S: {}", e.toString());
            }
        }
    }

    private static String label() {
        return System.getProperty(LABEL_PROP, "run").replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /** Flush/cierre al detener el server (llamar desde server stopping). Idempotente. */
    public void close() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            if (writer != null) {
                try {
                    writer.flush();
                    writer.close();
                    LOGGER.info("[Parity] dump cerrado: {} chunks", recorded);
                } catch (IOException e) {
                    LOGGER.error("[Parity] error cerrando dump: {}", e.toString());
                } finally {
                    writer = null;
                }
            }
        }
    }

    public boolean isRecording() {
        return ENABLED && writer != null;
    }

    public long recordedCount() {
        synchronized (lock) {
            return recorded;
        }
    }

    static { // log de arranque temprano si el flag llegó pero quedó mal formado
        if (ENABLED) {
            LOGGER.info("[Parity] activado (label={}, out={})",
                    System.getProperty(LABEL_PROP, "run"),
                    System.getProperty(OUT_PROP, "<default build/parity-<label>.txt>"));
        }
    }
}
