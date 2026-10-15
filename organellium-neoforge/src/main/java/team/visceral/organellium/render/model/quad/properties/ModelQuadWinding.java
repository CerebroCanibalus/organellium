// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/model/quad/properties/ModelQuadWinding.java
// Organellium module: neoforge
package team.visceral.organellium.render.model.quad.properties;

public enum ModelQuadWinding {
    CLOCKWISE(new int[] { 0, 1, 2, 2, 3, 0 }),
    COUNTERCLOCKWISE(new int[] { 0, 3, 2, 1, 0, 2 });

    private final int[] indices;

    ModelQuadWinding(int[] indices) {
        this.indices = indices;
    }

    public int[] getIndices() {
        return this.indices;
    }
}