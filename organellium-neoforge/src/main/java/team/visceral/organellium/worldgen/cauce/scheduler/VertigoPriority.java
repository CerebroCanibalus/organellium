// [DELTA] Organellium (2026-08-28) - Module: neoforge
package team.visceral.organellium.worldgen.cauce.scheduler;

import team.visceral.cytoplasm.scheduler.region.VerticalPriority;
import team.visceral.organellium.worldgen.cauce.metrics.VertigoMetrics;
import team.visceral.organellium.impl.render.chunk.ChunkUpdateType;
import team.visceral.organellium.impl.render.chunk.RenderSection;

import java.util.ArrayDeque;
import java.util.Map;

/**
 * W1 VERTIGO fase 1 - prioridad vertical para las colas de rebuild.
 *
 * <p>Wrapper thin sobre {@link VerticalPriority} de Cytoplasm que conoce
 * {@code RenderSection} (Minecraft-specific). El algoritmo generico de
 * scoring vive en Cytoplasm (testeable sin Minecraft); este wrapper lo
 * adapta a nuestros tipos y mantiene la telemetria W1.</p>
 *
 * <p><b>El problema</b>: en floods (teleport, carga de mundo), cientos de
 * secciones entran en las colas de rebuild y se procesan en orden de traversal
 * del occlusion culler (radial XZ, SIN Y) - el terreno aparece bottom-up,
 * no desde la Y del jugador.</p>
 *
 * <p><b>La solucion</b>: reordenar cada cola por
 * {@code score = dx^2 + W*dy^2 + dz^2} antes de que {@code submitRebuildTasks}
 * la drene hacia la lane BUILD. Las secciones a la altura del jugador se
 * meshing-ean primero; el estado final es identico (pure ordering).</p>
 *
 * <p><b>Costo</b>: O(n log n) solo cuando la cola supera
 * {@link VertigoConfig#minQueueSize()} - costo cero en updates pequenos,
 * despreciable frente al coste del meshing mismo.</p>
 *
 * <p>FASE 1.E: el algoritmo se movio a {@code cytoplasm.scheduler.region}
 * para que Cytoplasm pueda ofrecer la misma priorizacion a server-side
 * worldgen sin coupling a Minecraft types.</p>
 */
public final class VertigoPriority {

    /** Adapter: extracts X/Y/Z from a RenderSection centre. */
    private static final VerticalPriority.PositionExtractor<RenderSection> SECTION_EXTRACTOR =
            new VerticalPriority.PositionExtractor<>() {
                @Override public double x(RenderSection s) { return s.getCenterX(); }
                @Override public double y(RenderSection s) { return s.getCenterY(); }
                @Override public double z(RenderSection s) { return s.getCenterZ(); }
            };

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
        // Delegate to Cytoplasm's generic algorithm. TimSort stable -
        // ties preserve the input order.
        VerticalPriority.sortByVerticalProximity(sections, camX, camY, camZ, yWeight, SECTION_EXTRACTOR);
        queue.clear();
        for (RenderSection section : sections) {
            queue.add(section);
        }
        // Telemetría anti-autoengano: probar que el reordenado SE EJECUTO.
        VertigoMetrics.getInstance().recordSortApplied(sections.length);
    }
}