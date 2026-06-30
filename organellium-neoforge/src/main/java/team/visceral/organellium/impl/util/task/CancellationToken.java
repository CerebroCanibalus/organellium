package team.visceral.organellium.impl.util.task;

public interface CancellationToken {
    boolean isCancelled();

    void setCancelled();
}
