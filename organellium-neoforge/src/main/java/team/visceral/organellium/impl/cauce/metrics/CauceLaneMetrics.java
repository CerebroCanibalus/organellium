package team.visceral.organellium.impl.cauce.metrics;

public record CauceLaneMetrics(long submitted, long completed, long failed, long rejected, long active, long queued, long importantQueued) {
}
