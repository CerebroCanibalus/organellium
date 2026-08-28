// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/render/chunk/sprite/SpriteTransparencyLevel.java
// Organellium module: neoforge
package team.visceral.organellium.impl.render.chunk.sprite;

public enum SpriteTransparencyLevel {
    OPAQUE,
    TRANSPARENT,
    TRANSLUCENT;

    /**
     * {@return whichever level has a higher ordinal, i.e. requires a better render pass}
     */
    public SpriteTransparencyLevel chooseNextLevel(SpriteTransparencyLevel level) {
        return level.ordinal() >= this.ordinal() ? level : this;
    }
}
