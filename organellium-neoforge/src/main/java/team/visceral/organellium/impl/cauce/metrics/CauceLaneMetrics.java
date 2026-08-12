package team.visceral.organellium.impl.cauce.metrics;

// [DELTA] — Módulo Cauce: métricas agregadas de una lane (enviados/completados/fallos).
public record CauceLaneMetrics(long submitted, long completed, long failed, long rejected, long active, long queued, long importantQueued) {
}
