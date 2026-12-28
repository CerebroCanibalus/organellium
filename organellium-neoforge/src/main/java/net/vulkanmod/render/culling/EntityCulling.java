package net.vulkanmod.render.culling;

import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.vulkanmod.Initializer;
import net.vulkanmod.render.chunk.RenderSection;
import net.vulkanmod.render.chunk.SectionGrid;
import net.vulkanmod.render.chunk.WorldRenderer;

public final class EntityCulling {
    private static final byte UNKNOWN = -1;
    private static final byte HIDDEN = 0;
    private static final byte VISIBLE = 1;
    private static final int MAX_SECTIONS_TO_TEST = 32;

    private static int cachedFrame = Integer.MIN_VALUE;
    private static final Long2ByteOpenHashMap sectionVisibilityCache = new Long2ByteOpenHashMap();

    static {
        sectionVisibilityCache.defaultReturnValue(UNKNOWN);
    }

    private EntityCulling() {
    }

    public static boolean isVisible(Frustum frustum, AABB aabb) {
        // [DELTA] CULLING 2.0 F4 (2026-12-20): la perilla entityCulling VUELVE a decidir y el cull
        // lee VisibilityState: frustum del frame, seccion visitada por el grafo aplicado e Hi-Z del
        // frame (solo fresco). Sin dato = visible. (o_O)
        if (!CullFlags.ENTITIES || !Initializer.CONFIG.entityCulling || VisibilityState.conservative()) {
            return frustum.isVisible(aabb);
        }

        if (!frustum.isVisible(aabb)) {
            CullProbe.entidad(true, false, false);
            return false;
        }

        if (aabb.hasNaN() || aabb.isInfinite()) {
            return true;
        }

        boolean seccionVisible = true;
        WorldRenderer worldRenderer = WorldRenderer.getInstance();
        if (worldRenderer != null && worldRenderer.getSectionGrid() != null
                && VisibilityState.graphFrame() > 0) {
            int minSectionX = sectionCoord(aabb.minX);
            int maxSectionX = sectionCoord(aabb.maxX);
            int minSectionY = sectionCoord(aabb.minY);
            int maxSectionY = sectionCoord(aabb.maxY);
            int minSectionZ = sectionCoord(aabb.minZ);
            int maxSectionZ = sectionCoord(aabb.maxZ);
            int sectionCount = (maxSectionX - minSectionX + 1)
                    * (maxSectionY - minSectionY + 1)
                    * (maxSectionZ - minSectionZ + 1);
            if (sectionCount > 0 && sectionCount <= MAX_SECTIONS_TO_TEST) {
                SectionGrid grid = worldRenderer.getSectionGrid();
                seccionVisible = false;
                int frame = VisibilityState.graphFrame();
                resetCacheIfFrameChanged(frame);
                outer:
                for (int sx = minSectionX; sx <= maxSectionX; sx++) {
                    for (int sy = minSectionY; sy <= maxSectionY; sy++) {
                        for (int sz = minSectionZ; sz <= maxSectionZ; sz++) {
                            // [DELTA] (2026-12-20) OJO: `getSectionAtSectionPos` espera la Y RELATIVA
                            // a `minBuildHeight` (0..gridHeight-1), no la Y de seccion del mundo;
                            // isSectionVisible usa `getSectionAtBlockPos` que hace esa resta. (o_O)
                            if (isSectionVisible(grid, frame, sx, sy, sz)) {
                                seccionVisible = true;
                                break outer;
                            }
                        }
                    }
                }
            }
        }
        if (!seccionVisible) {
            CullProbe.entidad(false, true, false);
            return false;
        }

        if (VisibilityState.hizFresh(1) && DepthOcclusion.active()
                && DepthOcclusion.hidden(aabb.minX, aabb.minY, aabb.minZ,
                        aabb.maxX, aabb.maxY, aabb.maxZ, 2.0)) {
            CullProbe.entidad(false, false, true);
            return false;
        }

        return true;
    }

    private static int sectionCoord(double coordinate) {
        return SectionPos.blockToSectionCoord(Mth.floor(coordinate));
    }

    private static void resetCacheIfFrameChanged(int frame) {
        if (cachedFrame == frame) {
            return;
        }

        cachedFrame = frame;
        sectionVisibilityCache.clear();
    }

    private static boolean isSectionVisible(SectionGrid sectionGrid, int frame, int sectionX, int sectionY, int sectionZ) {
        long key = SectionPos.asLong(sectionX, sectionY, sectionZ);
        byte cached = sectionVisibilityCache.get(key);
        if (cached != UNKNOWN) {
            return cached == VISIBLE;
        }

        RenderSection section = sectionGrid.getSectionAtBlockPos(
                SectionPos.sectionToBlockCoord(sectionX),
                SectionPos.sectionToBlockCoord(sectionY),
                SectionPos.sectionToBlockCoord(sectionZ));
        boolean visible = section == null || section.getLastFrame() == frame;
        sectionVisibilityCache.put(key, visible ? VISIBLE : HIDDEN);

        return visible;
    }
}
