package team.visceral.organellium.impl.cauce.scheduler;

import team.visceral.organellium.impl.cauce.metrics.VertigoMetrics;
import team.visceral.organellium.impl.render.chunk.ChunkUpdateType;
import team.visceral.organellium.impl.render.chunk.RenderSection;

import java.util.Arrays;
import java.util.Map;
import java.util.ArrayDeque;

/**
 * W1 VERTIGO fase 1 — prioridad vertical para las colas de rebuild.
 *
 * <p><b>El problema</b>: en floods (teleport, carga de mundo), cientos de
 * secciones entran en las colas de rebuild y se procesan en orden de traversal
 * del occlusion culler (radial XZ, SIN Y) — el terreno aparece bottom-up,
 * no desde la Y del jugador.</p>
 *
 * <p><b>La solución</b>: reordenar cada cola por
 * {@code score = dx² + W·dy² + dz²} antes de que {@code submitRebuildTasks}
 * la drene hacia la lane BUILD. Las secciones a la altura del jugador se
 * meshing-ean primero; el estado final es idéntico (pure ordering).</p>
 *
 * <p><b>Costo</b>: O(n log n) solo cuando la cola supera
 * {@link VertigoConfig#minQueueSize()} — costo cero en updates pequeños,
 * despreciable frente al coste del meshing mismo.</p>
 */
// [DELTA] — plan v3 W1: VERTIGO fase 1 (política de Cauce).
public final class VertigoPriority {

    private VertigoPriority() {
    }

    /**
     * Reorders every rebuild queue by vertical proximity to the camera.
     * Called from {@code RenderSectionManager.createTerrainRenderList()} right
     * after the visitor fills the lists. No-op when VERTIGO is disabled or the
     * queue is below the flood threshold.
     */
    public static void sortRebuildLists(Map<ChunkUpdateType, ArrayDeque<RenderSection>> rebuildLists,
                                        double camX, double camY, double camZ) {
        if (!VertigoConfig.enabled()) {
            return;
        }
        float yWeight = VertigoConfig.yWeight();
        int minQueue = VertigoConfig.minQueueSize();
        for (ArrayDeque<RenderSection> queue : rebuildLists.values()) {
            if (queue.size() > minQueue) {
                sortByVerticalProximity(queue, camX, camY, camZ, yWeight);
            }
        }
    }

    private static void sortByVerticalProximity(ArrayDeque<RenderSection> queue,
                                                double camX, double camY, double camZ,
                                                float yWeight) {
        RenderSection[] sections = queue.toArray(new RenderSection[0]);
        // TimSort es estable — empates conservan el orden de traversal del culler.
        Arrays.sort(sections, (a, b) -> Double.compare(
                score(a, camX, camY, camZ, yWeight),
                score(b, camX, camY, camZ, yWeight)));
        queue.clear();
        for (RenderSection section : sections) {
            queue.add(section);
        }
        // Telemetría anti-autoengaño: probar que el reordenado SE EJECUTÓ.
        VertigoMetrics.getInstance().recordSortApplied(sections.length);
    }

    private static double score(RenderSection section, double camX, double camY, double camZ,
                                float yWeight) {
        double dx = section.getCenterX() - camX;
        double dy = section.getCenterY() - camY;
        double dz = section.getCenterZ() - camZ;
        return dx * dx + yWeight * dy * dy + dz * dz;
    }
}
