// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/gl/arena/PendingBufferCopyCommand.java
// Organellium module: neoforge
package team.visceral.organellium.render.gl.arena;

class PendingBufferCopyCommand {
    public final int readOffset;
    public final int writeOffset;

    public int length;

    PendingBufferCopyCommand(int readOffset, int writeOffset, int length) {
        this.readOffset = readOffset;
        this.writeOffset = writeOffset;
        this.length = length;
    }
}
