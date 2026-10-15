// [UPSTREAM via rebrand] (2026-08-28) - Original: org/embeddedt/embeddium/impl/util/task/CancellationToken.java
// Organellium module: neoforge
package team.visceral.organellium.common.util.task;

public interface CancellationToken {
    boolean isCancelled();

    void setCancelled();
}
