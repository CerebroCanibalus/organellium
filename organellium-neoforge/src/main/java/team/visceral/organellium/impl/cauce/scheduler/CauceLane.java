package team.visceral.organellium.impl.cauce.scheduler;

// [DELTA] — Módulo Cauce: prioridad/colas del scheduler.
public enum CauceLane {
    PREPARE,
    BUILD,
    SORT,
    UPLOAD,
    SERIAL,
    COMMIT
}
