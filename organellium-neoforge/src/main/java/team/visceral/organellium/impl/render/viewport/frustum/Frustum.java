// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/render/viewport/frustum/Frustum.java
// Organellium module: neoforge
package team.visceral.organellium.impl.render.viewport.frustum;

public interface Frustum {
    boolean testAab(float minX, float minY, float minZ, float maxX, float maxY, float maxZ);
}
