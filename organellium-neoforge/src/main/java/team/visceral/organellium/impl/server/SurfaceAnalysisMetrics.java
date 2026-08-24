package team.visceral.organellium.impl.server;

import net.minecraft.world.level.chunk.LevelChunkSection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Locale;

/**
 * W2.7: telemetría estructural de SurfaceRules + observación de PalettedContainer.
 *
 * <p>Diseñada para responder 2 preguntas antes de invertir en reescribir el bypass:
 * <ol>
 *   <li><b>¿Cuántos chunks caen en regla constante o trivial?</b>
 *       Si es alto (>20%), el SKIP completo (Opción 3) paga. Si es bajo, no.</li>
 *   <li><b>¿Cuántas resizes hace la paleta durante fill de SURFACE?</b>
 *       Si es alto (>10% chunks), el PRE-WARM (Opción 1) paga. Si es bajo, no.</li>
 * </ol>
 *
 * <p>Esta clase NO modifica el comportamiento de vanilla — solo OBSERVA.
 * Funciona con {@code -Dorganellium.fastsetter=false} (sin bypass).
 *
 * <p>Diseño: thread-safe via {@code volatile long} en los hot counters.
 * Kill switch: {@code -Dorganellium.surface.analysis=false}.</p>
 */
// [DELTA] — W2.7: telemetría pre-optimización (constant-rule + palette resize rate).
public final class SurfaceAnalysisMetrics {
    private static final Logger LOGGER = LoggerFactory.getLogger("SurfaceAnalysis");

    private static final boolean ENABLED = Boolean.parseBoolean(
            System.getProperty("organellium.surface.analysis", "true"));

    // Pregunta 1: clasificación de RuleSource (cuántos chunks caen en cada tipo).
    private static volatile long ruleConstant;
    private static volatile long ruleTrivial;
    private static volatile long ruleComplex;
    private static volatile long ruleUnknown;

    // Pregunta 2: observación de PalettedContainer durante buildSurface.
    // - palettedResizes: total de eventos donde palette.size creció.
    // - palettedResizedChunks: chunks donde AL MENOS una sección creció.
    private static volatile long palettedResizes;
    private static volatile long palettedResizedChunks;
    private static volatile long palettedResizedNonAirChunks; // chunks con ≥1 sección no-air redimensionada
    private static volatile long palettedObservedChunks;
    // Distribución de tamaños de paleta final (para saber qué tan grande crece).
    private static volatile long palettedFinalSizeSum;
    private static volatile long palettedFinalSizeMax;

    /**
     * ThreadLocal: snapshot del estado de cada chunk antes de que buildSurface corra.
     * Clave = chunk position (x,z). Valor = array de tamaños iniciales de paleta.
     */
    private static final ThreadLocal<ChunkPaletteSnapshot> CURRENT_SNAPSHOT =
            ThreadLocal.withInitial(ChunkPaletteSnapshot::new);

    public static final class ChunkPaletteSnapshot {
        public long chunkPos;
        public int[] initialPaletteSizes; // null hasta que captureSections se llame
        public boolean[] initialAirOnly; // secciones que eran AIR-only al inicio
        public RulePruner.AnalysisResult analysis;
        public boolean recorded;
        public ChunkPaletteSnapshot() { this.chunkPos = 0L; this.initialPaletteSizes = null; this.initialAirOnly = null; this.analysis = null; this.recorded = false; }
    }

    /**
     * W2.7: capturar tamaños iniciales de paleta por sección antes de buildSurface.
     * Llamar desde SurfaceSystemMixin.buildSurface HEAD.
     *
     * @param sections secciones del chunk (puede tener nulls para air-only).
     */
    public static void captureInitialPaletteSizes(LevelChunkSection[] sections, long chunkPos) {
        if (!ENABLED) return;
        ChunkPaletteSnapshot snap = CURRENT_SNAPSHOT.get();
        // Reset para este chunk (puede haber quedado del anterior).
        snap.chunkPos = chunkPos;
        snap.initialPaletteSizes = new int[sections.length];
        snap.initialAirOnly = new boolean[sections.length];
        snap.recorded = false;
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection s = sections[i];
            if (s == null) {
                snap.initialPaletteSizes[i] = -1;
                snap.initialAirOnly[i] = false;
                continue;
            }
            if (s.hasOnlyAir()) {
                snap.initialPaletteSizes[i] = -1; // sentinel: no observada (AIR-only)
                snap.initialAirOnly[i] = true;
                continue;
            }
            snap.initialPaletteSizes[i] = readPaletteSize(s);
            snap.initialAirOnly[i] = false;
        }
    }

    /**
     * W2.9: recapturar tamaños de paleta DESPUÉS del pre-warm, para que la
     * telemetría no cuente los resizes del propio pre-warm como si fueran
     * del fill vanilla. Llamar desde SurfaceSystemMixin.buildSurface HEAD
     * después de prewarmWithRollback().
     */
    public static void capturePostPrewarmPaletteSizes(LevelChunkSection[] sections) {
        if (!ENABLED) return;
        ChunkPaletteSnapshot snap = CURRENT_SNAPSHOT.get();
        if (snap.initialPaletteSizes == null) return;
        if (sections.length != snap.initialPaletteSizes.length) return;
        for (int i = 0; i < sections.length; i++) {
            LevelChunkSection s = sections[i];
            if (s == null) continue;
            if (s.hasOnlyAir()) continue; // sigue siendo AIR, sigue sentinel -1
            // Solo actualizar si antes era AIR-only: ahora tiene contenido del pre-warm.
            if (snap.initialAirOnly[i]) {
                snap.initialPaletteSizes[i] = readPaletteSize(s);
                snap.initialAirOnly[i] = false; // ya no es air-only
            }
            // Si NO era air-only originalmente, NO recapturar — querémos
            // comparar el tamaño pre-prewarm contra el tamaño post-fill
            // (para medir qué tanto crece el fill mismo).
        }
    }

    /**
     * W2.7: clasificar la regla del chunk. Llamar desde buildSurface HEAD después de captureInitial.
     */
    public static void classifyRule(Object ruleSource) {
        if (!ENABLED) return;
        RulePruner.AnalysisResult r = RulePruner.analyze(ruleSource);
        CURRENT_SNAPSHOT.get().analysis = r;
    }

    /**
     * W2.7: comparar tamaños finales vs iniciales, contar resizes y registrar análisis.
     * Llamar desde SurfaceSystemMixin.buildSurface RETURN.
     *
     * @param sections secciones del chunk después de buildSurface.
     */
    public static void recordFinalAndCompare(LevelChunkSection[] sections) {
        if (!ENABLED) return;
        ChunkPaletteSnapshot snap = CURRENT_SNAPSHOT.get();
        if (snap.recorded) return; // ya consumido
        snap.recorded = true;

        // Pregunta 1: clasificación de la regla.
        if (snap.analysis != null) {
            switch (snap.analysis) {
                case CONSTANT -> ruleConstant++;
                case TRIVIAL  -> ruleTrivial++;
                case COMPLEX  -> ruleComplex++;
                case UNKNOWN  -> ruleUnknown++;
            }
        } else {
            ruleUnknown++;
        }

        // Pregunta 2: comparar tamaños.
        if (snap.initialPaletteSizes == null) return;
        if (sections.length != snap.initialPaletteSizes.length) {
            // mismatch: descartar este chunk (defensivo)
            return;
        }
        palettedObservedChunks++;
        boolean anyResize = false;
        boolean anyNonAirResize = false;
        int finalSizeSum = 0;
        int finalSizeMax = 0;
        for (int i = 0; i < sections.length; i++) {
            int initial = snap.initialPaletteSizes[i];
            boolean wasAirOnly = snap.initialAirOnly != null && snap.initialAirOnly[i];
            if (initial < 0 && !wasAirOnly) continue; // null section, no se observa
            LevelChunkSection s = sections[i];
            if (s == null) continue;
            int finalSize = readPaletteSize(s);
            if (s.hasOnlyAir()) continue; // sigue siendo AIR, no resize
            if (finalSize > initial) {
                palettedResizes += (finalSize - initial);
                anyResize = true;
                if (!wasAirOnly) anyNonAirResize = true;
            }
            finalSizeSum += finalSize;
            if (finalSize > finalSizeMax) finalSizeMax = finalSize;
        }
        if (anyResize) palettedResizedChunks++;
        if (anyNonAirResize) palettedResizedNonAirChunks++;
        palettedFinalSizeSum += finalSizeSum;
        if (finalSizeMax > palettedFinalSizeMax) palettedFinalSizeMax = finalSizeMax;
    }

    /**
     * W2.7: lectura del tamaño de la paleta de una sección.
     * Usa API pública: {@code getStates().count(consumer)} con un HashSet
     * y contamos entradas únicas. O(N) pero solo 2 veces por chunk (HEAD/RETURN).
     */
    private static int readPaletteSize(LevelChunkSection section) {
        try {
            // API pública de LevelChunkSection (línea 149 decompilada 1.21.1).
            net.minecraft.world.level.chunk.PalettedContainer<net.minecraft.world.level.block.state.BlockState> states = section.getStates();
            if (states == null) return -1;
            // count(consumer) llama accept(state, count) por cada entry distinta.
            // Contamos el numero de accepts invocados.
            java.util.concurrent.atomic.AtomicInteger counter = new java.util.concurrent.atomic.AtomicInteger(0);
            states.count((state, count) -> counter.incrementAndGet());
            return counter.get();
        } catch (Exception e) {
            return -1;
        }
    }

    /**
     * W2.7: emitir telemetría agregada y reset. Llamado desde OrganelliumServerHarness.
     */
    public static synchronized String emitAndReset() {
        if (!ENABLED) return "";
        long rc = ruleConstant; ruleConstant = 0;
        long rt = ruleTrivial;  ruleTrivial = 0;
        long rx = ruleComplex;  ruleComplex = 0;
        long ru = ruleUnknown;  ruleUnknown = 0;

        long pr = palettedResizes;       palettedResizes = 0;
        long prc = palettedResizedChunks; palettedResizedChunks = 0;
        long prnc = palettedResizedNonAirChunks; palettedResizedNonAirChunks = 0;
        long poc = palettedObservedChunks; palettedObservedChunks = 0;
        long pfss = palettedFinalSizeSum; palettedFinalSizeSum = 0;
        long pfsm = palettedFinalSizeMax; palettedFinalSizeMax = 0;

        long totalRules = rc + rt + rx + ru;
        long pctDenom = totalRules > 0 ? totalRules : 1;
        double skipCandidatePct = (rc + rt) * 100.0 / pctDenom;
        double resizeChunkPct = poc > 0 ? prc * 100.0 / poc : 0.0;
        double nonAirResizeChunkPct = poc > 0 ? prnc * 100.0 / poc : 0.0;
        double avgFinalSize = poc > 0 ? (double) pfss / poc : 0.0;

        if (totalRules == 0 && poc == 0) return ""; // sin actividad

        return String.format(Locale.ROOT,
                "[SurfaceAnalysis] rules: total=%d constant=%d(%.1f%%) trivial=%d(%.1f%%) complex=%d(%.1f%%) unknown=%d | "
                        + "skip-candidate=%.1f%% | "
                        + "palette: observed=%d resizedChunks=%d(%.1f%%) nonAirResized=%d(%.1f%%) resizeEvents=%d avgFinalSize=%.1f maxFinalSize=%d",
                totalRules, rc, rc * 100.0 / pctDenom, rt, rt * 100.0 / pctDenom,
                rx, rx * 100.0 / pctDenom, ru,
                skipCandidatePct,
                poc, prc, resizeChunkPct, prnc, nonAirResizeChunkPct, pr, avgFinalSize, pfsm);
    }
}