// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/gl/attribute/GlVertexAttributeBinding.java
// Organellium module: neoforge
package team.visceral.organellium.render.gl.attribute;

public class GlVertexAttributeBinding extends GlVertexAttribute {
    private final int index;

    public GlVertexAttributeBinding(int index, GlVertexAttribute attribute) {
        super(attribute.getFormat(), attribute.getSize(), attribute.getCount(), attribute.isNormalized(), attribute.getPointer(), attribute.getStride(), attribute.isIntType());

        this.index = index;
    }

    public int getIndex() {
        return this.index;
    }
}
