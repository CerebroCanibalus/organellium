#!/usr/bin/env python3
"""
organellium_ab.py - A/B harness automatizado para Organellium.

Ejecuta 2 corridas de PREGEN (misma vista de chunks, distinto -D flags), parsea
los logs, extrae metricas, y genera reporte CSV + humano-legible.

Desde 2026-09-19 el unico test es PREGEN: el driver server-side
(OrganelliumPregenDriver) fuerza la generacion de un cuadrado Chebyshev de chunks
(radio hasta 128, cap vanilla = 32) via FORCED tickets y mide THROUGHPUT
(chunks/segundo) sin jugador moviendose. Los modos flight/teleport fueron
eliminados: median latencia/FPS de un jugador en movimiento, ruido para cambios
de worldgen < 10%.

Output en build/ab/<timestamp>_<name>/ con:
  - config_a.log, config_b.log           (logs crudos)
  - config_a_metrics.json, config_b_metrics.json
  - comparison.csv                       (tabla A vs B + delta)
  - report.txt                           (resumen humano-legible)

Uso:
  python scripts/organellium_ab.py --name "OwnSched off vs on" \\
      --config-a "-Dorganellium.motor.enabled=true" \\
      --config-b "-Dorganellium.motor.enabled=true -Dorganellium.cyt.ownScheduling=true" \\
      --radius 128 --seed 1024 --regen

Tambien modo --dry-run con --reuse-logs <dir>: reutiliza logs existentes sin re-ejecutar.

Metricas extraidas (regex-based, ASCII puro):
  - [Pregen] rate chunksPerSec (mean), DONE chunksPerSec, elapsed, total
  - [Pregen] tickets queued ms (ramp-up de tickets)
  - chunk total p50  (server thread, ChunkStepMixin)
  - SURFACE/FEATURES/CARVERS p50 (de phases:)
  - received->ready / ready->scheduled / scheduled->built p50+p99 ([Cauce])
  - e2e p50+p99 ([Cauce])
  - TPS avg, MSPT avg ([Harness])
  - offloads N, workerTime Xs ([Threading])
  - FastNoise attempts/applied (W3.10)

Leccion aplicada (regla 14): variabilidad entre corridas es enorme. Aceptar
varianza estadistica: promedios + delta umbral minimo (default 5%) para declarar
cambio real. El pregen es determinista (mundo fijo, seed fija, sin jugador en
movimiento): el control es la dispersion min/mediana/max entre repes, NO el swap.

Leccion aplicada (regla 14): flags -D deben propagarse al JVM forked.
build.gradle.kts ya tiene systemProperty() explicito; este harness los
agrega via --extra al gradle task.
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import statistics
import subprocess
import sys
import threading
import time
from datetime import datetime
from pathlib import Path

# Forzar UTF-8 en Windows
if sys.platform == "win32":
    sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    sys.stderr.reconfigure(encoding="utf-8", errors="replace")

REPO_ROOT = Path(__file__).parent.parent.resolve()
RUN_DIR = REPO_ROOT / "organellium-neoforge" / "run"
REQUEST_FILE = RUN_DIR / "benchmark-request.txt"
OPTIONS_FILE = REPO_ROOT / "scripts" / "benchmark-options.txt"

# ---------------------------------------------------------------------------
# MUNDOS DEL BENCH: NO SE CONSERVAN (2026-10-17)
# ---------------------------------------------------------------------------
# El autopilot crea organellium-bench-<seed> en organellium-neoforge/run/saves y
# lo borra al EMPEZAR (regen=true) si ya existe. Eso deja SIEMPRE el mundo del
# ULTIMO run en disco (hasta cientos de MB de region files que nadie analiza).
# Aca se purga al TERMINAR cada corrida (el JVM ya salio -> archivos libres).
# Escape para inspeccionar el terreno: ORGANELLIUM_KEEP_WORLD=1
# SOLO se borra el prefijo del bench: jamas un mundo ajeno (New World, etc.).
BENCH_WORLD_PREFIX = "organellium-bench-"
# Politica del proyecto (General, 2026-10-18): los mundos NO se conservan. Se purga
# TODO mundo que viva dentro del proyecto (incluido un "New World" creado a mano en
# run/saves): son artefactos de corrida, no datos. Los bench se purgan siempre; el
# resto queda cubierto por la misma pasada. Escape: ORGANELLIUM_KEEP_WORLD=1.
SAVES_DIRS = (
    RUN_DIR / "saves",
    REPO_ROOT / "run" / "saves",
    REPO_ROOT / "vanilla-baseline" / "run" / "saves",
)
KEEP_WORLD = os.environ.get("ORGANELLIUM_KEEP_WORLD", "").strip() not in ("", "0", "false")


def purge_bench_worlds(why=""):
    """Borra los mundos del proyecto (los del bench SIEMPRE; el resto tambien).

    Solo mira DENTRO del proyecto (SAVES_DIRS): jamas toca una ruta ajena.
    """
    if KEEP_WORLD:
        print("[INFO] mundos CONSERVADOS (ORGANELLIUM_KEEP_WORLD=1)", flush=True)
        return
    for root in SAVES_DIRS:
        if not root.is_dir():
            continue
        for d in sorted(root.iterdir()):
            if not d.is_dir():
                continue
            mb = sum(p.stat().st_size for p in d.rglob("*") if p.is_file()) / 1e6
            try:
                shutil.rmtree(d)
                tag = "bench" if d.name.startswith(BENCH_WORLD_PREFIX) else "proyecto"
                print(f"[INFO] mundo ({tag}) borrado: {d.name} ({mb:.1f} MB) {why}", flush=True)
            except OSError as e:
                print(f"[WARN] no pude borrar {d.name} (archivo en uso?): {e}", flush=True)
AB_BASE = REPO_ROOT / "build" / "ab"

MAX_RADIUS = 128
DEFAULT_RADIUS = 128
DEFAULT_VIEW = 8
# Margen de startup medido en esta maquina ~25s (mod loading + carga de mundo).
# [DELTA] (2026-10-26) OVERRIDE POR ENTORNO: el build del arbol OpenCL en frio tarda MINUTOS
# (`clBuildProgram` del overworld) y con los margenes fijos el harness lo mata a mitad: la corrida
# sale "SIN DONE" y ademas deja la cache sin escribir. Con ORGANELLIUM_AB_STARTUP_MARGIN se hace
# UNA corrida de calentamiento larga y el resto son rapidas (el .clbin queda en disco).
STARTUP_MARGIN_SEC = int(os.getenv("ORGANELLIUM_AB_STARTUP_MARGIN", "90"))
# Margen extra sobre el timeout in-game del autopilot (que es la red primaria).
HARD_KILL_EXTRA_SEC = int(os.getenv("ORGANELLIUM_AB_HARD_KILL_EXTRA", "120"))


# =============================================================================
# HUELLA DE BUILD (blindaje 2026-10-17)
# =============================================================================


def build_fingerprint():
    """Huella del artefacto que el juego carga: `build/classes/java/main` + `resources/main`.

    POR QUE (landmine medido 2026-10-16, el A/B `memo_gate_r22`): el harness RECOMPILA entre
    repeticiones. Si el fuente cambia durante un A/B, r1 corre un build y r2/r3 otro -> las
    corridas de "la misma config" dejan de ser comparables y el resultado es humo. Paso
    literalmente: r1 valido, r2/r3 muertos por un error de compilacion introducido a mitad de
    vuelo, y el harness igual imprimio "[VEREDICTO VALIDO] 3 repeticiones".

    La huella usa (cantidad, bytes, mtime mas reciente) del arbol compilado: con el fuente
    quieto Gradle queda "up-to-date", no recompila y la huella NO cambia. Si recompila, cambia
    -> el A/B se declara invalido en vez de promediar builds distintos.
    (Conservador a proposito: puede marcar invalido un recompilado inocuo; nunca deja pasar uno
    real. Preferimos un falso rojo a un falso verde.)
    """
    count = 0
    total = 0
    newest = 0.0
    build_dir = REPO_ROOT / "organellium-neoforge" / "build"
    for sub in ("classes/java/main", "resources/main"):
        root = build_dir / sub
        if not root.is_dir():
            continue
        for f in root.rglob("*"):
            try:
                if f.is_file():
                    st = f.stat()
                    count += 1
                    total += st.st_size
                    newest = max(newest, st.st_mtime)
            except OSError:
                pass
    h = hashlib.md5()
    h.update(f"{count}|{total}|{newest:.3f}".encode())
    return h.hexdigest()[:10]


def git_state():
    """Estado de git -- INFORMATIVO, no causal (2026-10-17).

    `git status` cambia con CUALQUIER edicion, incluso de docs, y una edicion de docs no puede
    cambiar el comportamiento del juego. Meterlo en la huella causaba falsos rojos. El criterio
    causal es el ARTEFACTO (arriba); esto explica *por que* cambio, si cambio.
    """
    try:
        head = subprocess.run(["git", "rev-parse", "--short", "HEAD"], cwd=str(REPO_ROOT),
                              capture_output=True, text=True).stdout.strip()
        dirty = subprocess.run(["git", "status", "--porcelain"], cwd=str(REPO_ROOT),
                               capture_output=True, text=True).stdout.strip()
        n = len([l for l in dirty.splitlines() if l.strip()])
        return f"{head} (sin commitear: {n})"
    except Exception:
        return "(git unavailable)"


# =============================================================================
# PARSERS DE LOG
# =============================================================================


def parse_log(log_path):
    """Parsea un log de pregen y retorna dict de metricas agregadas.

    Estrategia: por cada linea relevante, guardar la lista de samples;
    al final, calcular p50/p99/media/desviacion por metrica.
    """
    if not log_path.exists():
        return None

    samples = {
        # [Pregen] throughput (MAYOR es mejor)
        "pregen_rate": [],            # chunksPerSec por ventana
        "fill_ms": [],                # ms/chunk del fill de ruido (metrica de DECISION de GPU-R)
        "pregen_final_rate": [],      # chunksPerSec de la linea DONE
        "pregen_elapsed": [],         # segundos de la linea DONE (MENOR mejor)
        "pregen_total": [],           # chunks objetivo
        "pregen_ticket_ms": [],       # ms en encolar todos los tickets
        "harness_chunks_per_sec": [], # [Throughput] del harness vanilla
        # Chunk total + phases (server thread)
        "chunk_total_p50": [],
        "surface_p50": [],
        "features_p50": [],
        "carvers_p50": [],
        "noise_p50": [],
        # [Cauce] latencias por fase
        "received_to_ready_p50": [],
        "received_to_ready_p99": [],
        "ready_to_scheduled_p50": [],
        "ready_to_scheduled_p99": [],
        "scheduled_to_built_p50": [],
        "scheduled_to_built_p99": [],
        "e2e_p50": [],
        "e2e_p99": [],
        "admit_accepted": [],
        "admit_rejected": [],
        # [Harness] TPS/MSPT
        "tps": [],
        "mspt": [],
        # [Threading] offloads + workerTime
        "offloads": [],
        "worker_time": [],
        # W3.10 FastNoise
        "fastnoise_attempts": [],
        "fastnoise_applied": [],
        "fastnoise_avg_ms": [],
        # W-Batching
        "batching_dispatched": [],
        "batching_fallbacks": [],
        # [Pregen] DISSECTION (diseccion por proceso: trabajo real por fase + paralelismo)
        "phase_work": [],
        "parallelism": [],
        "wall_per_chunk": [],
        # [Pipeline] SONDA SERVER-SIDE (2026-10-20): request->FULL del SERVIDOR.
        # (La de Cauce es del CLIENTE; esta es la del server.) El histograma es ACUMULATIVO,
        # asi que el valor FINAL de la corrida es el que se usa (las claves _final).
        "pipeline_p50_final": [],
        "pipeline_p95_final": [],
        "pipeline_p99_final": [],
        "pipeline_completed_final": [],
        "pipeline_inflight_final": [],
    }

    with open(log_path, "r", encoding="utf-8", errors="replace") as f:
        lines = f.readlines()

    last_offloads = 0
    last_worker_time = 0.0
    gate_flags = {}
    # [Pipeline] server-side: el histograma es ACUMULATIVO => guardamos el ULTIMO valor
    # (el de la corrida completa), no el promedio de las ventanas.
    last_pipeline = {"p50": None, "p95": None, "p99": None, "completed": None, "inflight": None}

    for line in lines:
        # --- [Pregen] START / DONE / progress / tickets ---
        # [W3.10 FastNoise] attempts=N applied=N(..%) ... | avg=NN.NNms/chunk [medicion=...]
        # El FILL es la metrica con ruido BAJO (+-4% medido 2026-10-18) y es lo unico que el
        # camino GPU toca: el rate tiene +-30-57% y NO sirve para decidir esta linea.
        m = re.search(r"\[W3\.10 FastNoise\].*?avg=([0-9.]+)ms/chunk", line)
        if m:
            samples["fill_ms"].append(float(m.group(1)))
        m = re.search(r"\[Pregen\] START radius=(\d+) total=(\d+)", line)
        if m:
            samples["pregen_total"].append(int(m.group(2)))

        m = re.search(
            r"\[Pregen\] DONE radius=(\d+) total=(\d+) elapsed=([0-9.]+)s chunksPerSec=([0-9.]+)",
            line,
        )
        if m:
            samples["pregen_total"].append(int(m.group(2)))
            samples["pregen_elapsed"].append(float(m.group(3)))
            samples["pregen_final_rate"].append(float(m.group(4)))

        m = re.search(
            r"\[Pregen\] progress=(\d+)/(\d+) remaining=(\d+) elapsed=([0-9.]+)s "
            r"rate=([0-9.]+) chunksPerSec",
            line,
        )
        if m:
            samples["pregen_rate"].append(float(m.group(5)))

        m = re.search(r"\[Pregen\] tickets queued: (\d+) \((\d+)ms\)", line)
        if m:
            samples["pregen_ticket_ms"].append(int(m.group(2)))

        # --- [Throughput] del harness vanilla (tickingGenerated) ---
        m = re.search(r"\[Throughput\].*chunksPerSec=([0-9.]+)", line)
        if m:
            samples["harness_chunks_per_sec"].append(float(m.group(1)))

        # --- [Pipeline] sonda server-side (request -> FULL) ---
        # Formato: [Pipeline] server request->ready n=225 p50=4095ms p95=5791ms p99=8191ms
        #          max=9575ms fail=0 | vuelo=303 (Little: ...)
        m = re.search(r"\[Pipeline\] server request->ready n=(\d+)", line)
        if m:
            last_pipeline["completed"] = int(m.group(1))
        m = re.search(
            r"\[Pipeline\].*?p50=([0-9.]+)ms.*?p95=([0-9.]+)ms.*?p99=([0-9.]+)ms", line
        )
        if m:
            last_pipeline["p50"] = float(m.group(1))
            last_pipeline["p95"] = float(m.group(2))
            last_pipeline["p99"] = float(m.group(3))
        m = re.search(r"\[Pipeline\].*?vuelo=(\d+)", line)
        if m:
            last_pipeline["inflight"] = int(m.group(1))

        # --- Chunk total + phases ---
        m = re.search(r"chunk total p50=([0-9.]+)ms", line)
        if m:
            samples["chunk_total_p50"].append(float(m.group(1)))
        for phase, key in [
            ("SURFACE", "surface_p50"),
            ("FEATURES", "features_p50"),
            ("CARVERS", "carvers_p50"),
            ("NOISE=", "noise_p50"),
        ]:
            mm = re.search(rf"{phase}=([0-9.]+)ms", line)
            if mm:
                samples[key].append(float(mm.group(1)))

        # --- [Cauce] latencias ---
        for stage, suffix in [
            ("received->ready", "received_to_ready"),
            ("ready->scheduled", "ready_to_scheduled"),
            ("scheduled->built", "scheduled_to_built"),
            ("e2e", "e2e"),
        ]:
            mm = re.search(rf"{stage}: p50=([0-9.]+) p95=([0-9.]+) p99=([0-9.]+)", line)
            if mm:
                samples[f"{suffix}_p50"].append(float(mm.group(1)))
                samples[f"{suffix}_p99"].append(float(mm.group(3)))

        # --- ADMIT ---
        mm = re.search(r"ADMIT accepted=(\d+) rejected=(\d+) ratio=([0-9.]+)%", line)
        if mm:
            samples["admit_accepted"].append(int(mm.group(1)))
            samples["admit_rejected"].append(int(mm.group(2)))

        # --- [Harness] TPS/MSPT ---
        mm = re.search(r"TPS=([0-9.]+)\s+avg MSPT=([0-9.]+)ms", line)
        if mm:
            samples["tps"].append(float(mm.group(1)))
            samples["mspt"].append(float(mm.group(2)))

        # --- [Threading] offloads + workerTime (delta per window) ---
        mm = re.search(r"offloads=(\d+) workerTime=([0-9.]+)s", line)
        if mm:
            cur_offloads = int(mm.group(1))
            cur_worker_time = float(mm.group(2))
            samples["offloads"].append(cur_offloads - last_offloads)
            samples["worker_time"].append(cur_worker_time - last_worker_time)
            last_offloads = cur_offloads
            last_worker_time = cur_worker_time

        # --- W3.10 FastNoise ---
        mm = re.search(r"attempts=(\d+) applied=(\d+)", line)
        if mm:
            samples["fastnoise_attempts"].append(int(mm.group(1)))
            samples["fastnoise_applied"].append(int(mm.group(2)))
        mm = re.search(r"avg=([0-9.]+)ms/chunk", line)
        if mm and "FastNoise" in line:
            samples["fastnoise_avg_ms"].append(float(mm.group(1)))

        # --- [Pregen] DISSECTION: trabajo real por fase + paralelismo ---
        m = re.search(
            r"\[Pregen\] DISSECTION chunks=(\d+) wall=([0-9.]+)s achieved=([0-9.]+) "
            r"chunksPerSec phaseWork=([0-9.]+)s parallelism=([0-9.]+) wallPerChunk=([0-9.]+)ms",
            line,
        )
        if m:
            samples["phase_work"].append(float(m.group(4)))
            samples["parallelism"].append(float(m.group(5)))
            samples["wall_per_chunk"].append(float(m.group(6)))

        # Filas de la tabla de diseccion: PHASE count total_ms mean_ms %work ...
        # El mean_ms es el costo REAL por chunk de esa fase (a diferencia del p50).
        # OJO: la PRIMERA fila (SURFACE) sale pegada a la cabecera en la misma linea
        # ("where%n  SURFACE  4565 ..."), por eso el patron NO exige el prefijo "]: ".
        m = re.search(
            r"(SURFACE|FEATURES|CARVERS|STRUCTURE_STARTS|BIOMES|NOISE|"
            r"INITIALIZE_LIGHT|STRUCTURE_REFERENCES|SPAWN|LIGHT|FULL)\s+(\d+)\s+"
            r"([0-9.]+)\s+([0-9.]+)\s+([0-9.]+)%",
            line,
        )
        if m:
            samples.setdefault(f"phase_{m.group(1).lower()}_mean", []).append(float(m.group(4)))

        # --- [MixinGate] senal POSITIVA de que un mixin gateado por flag se aplico ---
        # Sin esto, "NEUTRAL" y "el mixin nunca se aplico" son indistinguibles.
        # Se guarda como 1.0/0.0 para que atraviese la misma maquinaria de stats.
        m = re.search(r"\[MixinGate\] (\S+) (APLICADO|NO APLICADO) \(flag ([^=]+)=([a-z]+)\)", line)
        if m:
            gate_key = f"gate_{m.group(1).lower()}"
            samples.setdefault(gate_key, []).append(1.0 if m.group(2) == "APLICADO" else 0.0)
            gate_flags[gate_key] = m.group(3)

        # --- W-Batching ---
        mm = re.search(r"batched=(\d+)", line)
        if mm and "Batching" in line:
            samples["batching_dispatched"].append(int(mm.group(1)))
        mm = re.search(r"fallbacks=(\d+)", line)
        if mm and "Batching" in line:
            samples["batching_fallbacks"].append(int(mm.group(1)))

    # Volcar la ULTIMA lectura de la sonda server-side (histograma acumulativo).
    for key, val in last_pipeline.items():
        if val is not None:
            samples[f"pipeline_{key}_final"].append(val)

    # Calcular estadisticas
    out = {}
    for k, vals in samples.items():
        if not vals:
            out[k] = {"n": 0, "mean": 0, "median": 0, "min": 0, "max": 0, "stdev": 0, "sum": 0}
        else:
            out[k] = {
                "n": len(vals),
                "mean": round(statistics.mean(vals), 3),
                "median": round(statistics.median(vals), 3),
                "min": round(min(vals), 3),
                "max": round(max(vals), 3),
                "stdev": round(statistics.stdev(vals), 3) if len(vals) > 1 else 0,
                "sum": round(sum(vals), 3),
            }
    out["__gateflags"] = gate_flags
    return out


def merge_metrics(metrics_list):
    """Combina las metricas de N corridas de la MISMA config.

    Cada corrida ya viene colapsada por parse_log a {key: {n, mean, median, ...}}.
    Para combinar tomamos el `mean` de cada corrida como UN sample de la config y
    recalculamos las estadisticas ENTRE corridas. Es lo que queremos medir: la
    varianza run-to-run, no la varianza intra-corrida.

    Marca `__runs` para que compare() sepa que hay >=2 corridas y use la MEDIANA
    entre corridas (mas robusta contra un outlier) en vez de la media.
    """
    keys = set()
    for m in metrics_list:
        if m:
            keys.update(m.keys())

    out = {"__runs": len(metrics_list)}
    for k in keys:
        if k.startswith("__"):
            continue
        vals = [m.get(k, {}).get("mean", 0) for m in metrics_list if m]
        if not vals:
            out[k] = {"n": 0, "mean": 0, "median": 0, "min": 0, "max": 0, "stdev": 0, "sum": 0}
            continue
        out[k] = {
            "n": len(vals),
            "mean": round(statistics.mean(vals), 3),
            "median": round(statistics.median(vals), 3),
            "min": round(min(vals), 3),
            "max": round(max(vals), 3),
            "stdev": round(statistics.stdev(vals), 3) if len(vals) > 1 else 0,
            "sum": round(sum(vals), 3),
        }
    return out


# =============================================================================
# EJECUCION DEL PREGEN
# =============================================================================


def compute_timeout(radius):
    """Timeout in-game del autopilot (espejo de BenchmarkAutoPilot.computeTimeout)."""
    total = (2 * radius + 1) ** 2
    return max(900, total // 10 + 300)


def write_request_file(lines_req):
    """Escribe request file (consume-on-delete) + copia options.txt del harness."""
    RUN_DIR.mkdir(parents=True, exist_ok=True)
    if REQUEST_FILE.exists():
        REQUEST_FILE.unlink()
    if OPTIONS_FILE.exists():
        import shutil
        shutil.copy2(OPTIONS_FILE, RUN_DIR / "options.txt")
    REQUEST_FILE.write_text("\n".join(lines_req) + "\n", encoding="ascii")


def kill_tree(proc):
    """Mata el ARBOL del proceso lanzado (cmd -> gradlew.bat -> java).

    NUNCA un kill masivo de java: deja el JVM del juego a medias con el mundo y
    latest.log BLOQUEADOS, y la corrida siguiente aborta con 'Failed to read level
    ... data' (bug observado 2026-09-19). Con 16 configs en serie un solo cuelgue
    envenenaria todo el resto.
    """
    try:
        if sys.platform == "win32":
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(proc.pid)],
                           capture_output=True)
        else:
            proc.kill()
    except Exception as e:
        print(f"[WARN] kill_tree fallo: {e}", flush=True)
    try:
        proc.wait(timeout=10)
    except Exception:
        pass


# [DELTA] (2026-10-21) EL HUERFANO DEL CLIENTE (CONTAMINACION DE CPU MEDIDA).
# El JVM del juego (runClient) lo lanza el DAEMON de Gradle, NO el cliente `gradlew`:
# `taskkill /T /F /PID <gradlew>` NO lo mata (el arbol del cliente no lo contiene).
# MEDIDO: el cliente de la corrida A seguia VIVO durante la corrida B => dos clientes
# renderizando a la vez => `cores_avg=8,1` con un tope de 6 (imposible sin clientes
# extra) y la tasa de cada corrida medida con la CPU compartida.
# SOLUCION: cada corrida mete un MARCADOR UNICO en la linea de comandos del JVM
# (`-Dorg.organellium.abrun=<id>`, via `organellium.jvm.extra`) y al terminar se
# matan SOLO esos PIDs. NUNCA un kill masivo de java (mata el mundo del General).
AB_RUN_MARKER = "organellium.abrun="

# [DELTA] (2026-10-21) JFR opcional (--jfr): perfil de CPU exacto por hilo.
JFR_ENABLED = os.environ.get("ORGANELLIUM_AB_JFR", "0").strip() not in ("0", "", "false")

# [DELTA] (2026-10-26) Monitor de CPU/GPU DEL PROCESO DEL JUEGO en cada corrida (default ON).
# Se apaga con ORGANELLIUM_AB_MONITOR=0. Ver scripts/monitor_proceso.ps1.
MONITOR_ENABLED = os.environ.get("ORGANELLIUM_AB_MONITOR", "1").strip() not in ("0", "", "false")


def jvm_args_with_marker(extra_args, run_id):
    """Los args de JVM de la corrida: el tope de CPU (SIN ESPACIOS: `gradlew.bat`
    parte los argumentos con espacios y el marcador se perderia) + el MARCADOR
    UNICO de la corrida.

    El marcador va como un `-Dorganellium.abrun=<id>` aparte (sin espacios) y
    `build.gradle.kts` lo reenvia al JVM del juego => el arnes puede matar SOLO
    ese JVM al terminar (ver kill_marked_game_jvms).
    """
    user = ""
    for a in extra_args:
        if a.startswith("-Dorganellium.jvm.extra="):
            user = a.split("=", 1)[1].strip()
    parts = [p for p in user.split() if p]
    if not any("ActiveProcessorCount" in p for p in parts):
        cap = os.environ.get("ORGANELLIUM_CPU_CAP", "6").strip()
        if cap and cap != "0":
            parts.append(f"-XX:ActiveProcessorCount={cap}")
    args = []
    if parts:
        # OJO: `gradlew.bat` parte los argumentos CON ESPACIOS => este valor no puede
        # llevar espacios (por eso el JFR va en su propia propiedad, ver abajo).
        args.append("-Dorganellium.jvm.extra=" + " ".join(parts))
    if JFR_ENABLED:
        # [DELTA] (2026-10-21) JFR: la atribucion EXACTA de CPU por hilo y pila de
        # llamadas (el `CpuGpuTimelineProfiler` miente: sus deltas por grupo dan picos
        # imposibles y no ve a los hilos del cliente).
        # NO se usa `-XX:StartFlightRecording`: el teardown de Vulkan mata el JVM y
        # `dumponexit` deja el fichero de 0 bytes. Lo arranca y descarga `jcmd`
        # (ver _jfr_capture), con el juego vivo.
        jfr = os.path.join(REPO_ROOT, "build", f"jfr_{run_id}.jfr")
        args.append(f"-Dorganellium.jvm.jfr=-Dorg.organellium.jfr.out={jfr}")
    args.append(f"-Dorganellium.abrun={run_id}")
    return args


def _java_pids_with_marker(marker):
    """PIDs de los JVM del juego cuya configuracion contiene `marker`.

    OJO: los -D del juego NO van en la linea de comandos (Gradle los mete en un
    ARGFILE: `clientRunVmArgs.txt`, referenciado con `@` al final del cmdline) =>
    hay que leer ese archivo para ver el marcador.
    """
    pids = []
    ps = ("(Get-CimInstance Win32_Process -Filter \"Name='java.exe'\" | "
          "Where-Object { $_.CommandLine -like '*fml.modFolders*' }).ProcessId")
    try:
        out = subprocess.run(["powershell", "-NoProfile", "-Command", ps],
                             capture_output=True, text=True, timeout=120)
        for line in (out.stdout or "").split():
            if line.strip().isdigit():
                pids.append(int(line.strip()))
    except Exception as e:
        print(f"[WARN] no pude listar los JVM del juego: {e}", flush=True)
        return pids

    out = []
    for pid in pids:
        try:
            cmd = subprocess.run(
                ["powershell", "-NoProfile", "-Command",
                 "(Get-CimInstance Win32_Process -Filter \"ProcessId=%d\").CommandLine" % pid],
                capture_output=True, text=True, timeout=60).stdout or ""
            hit = marker in cmd
            if not hit:
                # Los -D viven en el ARGFILE (@...txt): se lee y se busca el marcador.
                m = re.search(r'@("[^"]+"|\S+)', cmd)
                if m:
                    af = m.group(1).strip('"')
                    if os.path.exists(af):
                        with open(af, "r", encoding="utf-8", errors="replace") as f:
                            hit = marker in f.read()
            if hit:
                out.append(pid)
        except Exception as e:
            print(f"[WARN] no pude inspeccionar el JVM {pid}: {e}", flush=True)
    return out


def kill_marked_game_jvms(run_id):
    """Mata SOLO el JVM del juego de ESTA corrida (marcador unico)."""
    marker = AB_RUN_MARKER + run_id
    killed = []
    for pid in _java_pids_with_marker(marker):
        try:
            subprocess.run(["taskkill", "/T", "/F", "/PID", str(pid)],
                           capture_output=True)
            killed.append(pid)
        except Exception as e:
            print(f"[WARN] kill del JVM del juego fallo: {e}", flush=True)
    if killed:
        print(f"[INFO] JVM del juego de esta corrida terminado(s): {killed}", flush=True)
    return killed


def _jfr_capture(run_id, state):
    """Arranca el JFR en el JVM del juego y lo descarga con el juego VIVO.

    Motivo: el teardown de Vulkan mata el JVM (0xC0000409) y `dumponexit` deja el
    fichero de 0 bytes. Con `jcmd` el volcado ocurre mientras el juego sigue vivo.
    """
    jcmd = os.path.join(os.environ.get("JAVA_HOME", ""), "bin", "jcmd")
    if not os.path.exists(jcmd):
        jcmd += ".exe" if os.name == "nt" else ""
    if not os.path.exists(jcmd):
        jcmd = "jcmd"
    if not os.path.exists(jcmd) and not shutil.which("jcmd"):
        print("[WARN] jcmd no encontrado; sin captura JFR", flush=True)
        return
    pid = None
    for _ in range(180):
        pids = _java_pids_with_marker(AB_RUN_MARKER + run_id)
        if pids:
            pid = pids[0]
            break
        if state.get("stop"):
            return
        time.sleep(1)
    if pid is None:
        print("[WARN] no encontre el JVM del juego para el JFR", flush=True)
        return
    subprocess.run([jcmd, str(pid), "JFR.start", "name=ab", "settings=profile"],
                   capture_output=True, text=True)
    print(f"[INFO] JFR arrancado en el JVM {pid}", flush=True)
    deadline = time.time() + 300
    # [DELTA] (2026-10-27) EL BUG PAGADO: el dump se intentaba SOLO tras `stop`, pero el
    # pregen termina y el JVM se va antes (jcmd contestaba "19320:" = proceso muerto, y el
    # WARN lo confirmo en escalera_jfr2). Ahora se vuelca cada 12 s MIENTRAS vive: el ultimo
    # dump exitoso queda en el fichero y cubre la ventana del pregen. (⌒‿⌒)
    last_dump = 0.0
    while not state.get("stop") and time.time() < deadline:
        time.sleep(2)
        if time.time() - last_dump >= 12.0:
            r = subprocess.run([jcmd, str(pid), "JFR.dump", "name=ab",
                                "filename=" + state["path"]],
                               capture_output=True, text=True)
            if r.returncode == 0:
                last_dump = time.time()
    out = subprocess.run([jcmd, str(pid), "JFR.dump", "name=ab",
                          "filename=" + state["path"]], capture_output=True, text=True)
    if os.path.exists(state["path"]):
        print(f"[INFO] JFR descargado: {state['path']} "
              f"({os.path.getsize(state['path'])} bytes)", flush=True)
    else:
        print(f"[WARN] el JFR no se pudo descargar: {out.stdout[:200]} {out.stderr[:200]}", flush=True)


def _leer_monitor(csv_path, calentamiento=5):
    """[DELTA] (2026-10-26) Medias de CPU/GPU del PROCESO DEL JUEGO (ver monitor_proceso.ps1).

    POR QUE: sin esto, una tanda contaminada por otro proceso 3D se confunde con un cuello del
    codigo. Se descartan las primeras `calentamiento` muestras (carga de mundo, shaders).
    """
    filas = []
    try:
        with open(csv_path, "r", encoding="ascii", errors="replace") as f:
            for i, ln in enumerate(f):
                if i == 0:
                    continue
                p = ln.strip().split(",")
                if len(p) != 7:
                    continue
                try:
                    filas.append({
                        "cpu_pct": float(p[2]),
                        "cpu_cores": float(p[3]),
                        "gpu_pct": float(p[4]),
                        "gpu_3d": float(p[5]),
                        "vram_mb": float(p[6]),
                    })
                except ValueError:
                    continue
    except OSError:
        return {}
    est = filas[calentamiento:] if len(filas) > calentamiento else filas
    if not est:
        return {}

    def media(k):
        v = [r[k] for r in est if r[k] >= 0]
        return round(sum(v) / len(v), 2) if v else None

    out = {}
    for k in ("cpu_pct", "cpu_cores", "gpu_pct", "gpu_3d", "vram_mb"):
        val = media(k)
        if val is not None:
            out[k + "_media"] = val
    out["monitor_n"] = len(est)
    return out


def _monitor_capture(run_id, csv_path, state):
    """[DELTA] (2026-10-26) Mide CPU%/GPU% DEL JUEGO mientras dura la corrida.

    El script busca el JVM por el marcador de la corrida y termina solo cuando el proceso muere.
    Si no encuentra proceso o PowerShell falla, se avisa y la corrida sigue (nunca aborta).
    """
    script = os.path.join(REPO_ROOT, "scripts", "monitor_proceso.ps1")
    if not os.path.exists(script):
        print("[WARN] falta scripts/monitor_proceso.ps1; sin monitor de CPU/GPU", flush=True)
        return
    try:
        subprocess.run(
            ["powershell", "-NoProfile", "-ExecutionPolicy", "Bypass", "-File", script,
             "-Marcador", run_id, "-Salida", csv_path, "-Intervalo", "1"],
            cwd=REPO_ROOT, capture_output=True, text=True, timeout=3600,
        )
    except Exception as e:      # noqa: BLE001 - el monitor nunca puede tumbar la corrida
        print(f"[WARN] monitor de CPU/GPU fallo: {e}", flush=True)
        return
    m = _leer_monitor(csv_path)
    if m:
        state.update(m)
        print(f"[INFO] monitor: CPU {m.get('cpu_pct_media')}% "
              f"({m.get('cpu_cores_media')} de {os.cpu_count()} nucleos) | "
              f"GPU {m.get('gpu_pct_media')}% (3D {m.get('gpu_3d_media')}%) | "
              f"VRAM {m.get('vram_mb_media')} MB", flush=True)


def run_pregen(name, extra_args, radius, view, seed, regen, log_path, timeout_sec):
    """Ejecuta una corrida de pregen via gradlew runClient.

    Escribe mode=pregen radius=N view=V seed=S regen=true en benchmark-request.txt.
    El autopilot abre el mundo, arma el driver server-side y sale al terminar.
    """
    lines_req = ["mode=pregen", f"radius={radius}", f"view={view}", f"seed={seed}"]
    if regen:
        lines_req.append("regen=true")
    write_request_file(lines_req)

    total = (2 * radius + 1) ** 2
    # El marcador va al cmdline del JVM: SIN ESPACIOS (se parte por espacios en
    # build.gradle.kts) y sin caracteres raros.
    run_id = re.sub(r"[^A-Za-z0-9_.-]", "_", f"{name}_{int(time.time())}")
    print(f"[INFO] pregen '{name}' radius={radius} ({total} chunks) view={view} seed={seed} regen={regen}", flush=True)
    print(f"[INFO] extra: {' '.join(extra_args) if extra_args else '(none)'}", flush=True)
    _cap = jvm_args_with_marker(extra_args, run_id)
    print(f"[INFO] JVM args: {' '.join(_cap)} [tope CPU {os.environ.get('ORGANELLIUM_CPU_CAP', '6')} + marcador {run_id}]", flush=True)
    print(f"[INFO] timeout: {timeout_sec}s (in-game {compute_timeout(radius)}s)", flush=True)
    print(f"[INFO] log: {log_path}", flush=True)

    gradle_args = ([":organellium-neoforge:runClient", "--no-configuration-cache"]
                   + jvm_args_with_marker(extra_args, run_id) + extra_args)

    proc = subprocess.Popen(
        ["gradlew.bat"] + gradle_args,
        cwd=REPO_ROOT,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        encoding="utf-8",
        errors="replace",
        shell=False,
    )

    # [DELTA] (2026-10-21) Captura del JFR EN VIVO: el JVM del juego CRASHEA al salir
    # (0xC0000409, el teardown de Vulkan) => `dumponexit` deja el fichero de 0 bytes.
    # Se arranca el JFR por `jcmd` cuando aparece el JVM y se descarga al acabar el
    # pregen, con el juego todavia vivo.
    jfr_state = {"stop": False, "path": None}
    if JFR_ENABLED:
        jfr_state["path"] = os.path.join(REPO_ROOT, "build", f"jfr_{run_id}.jfr")
        threading.Thread(target=_jfr_capture, args=(run_id, jfr_state), daemon=True).start()

    # [DELTA] (2026-10-26) CPU%/GPU% del juego durante TODA la corrida (escribe el CSV segun
    # avanza; `collect` lo lee al final, asi que no hace falta unir el hilo).
    if MONITOR_ENABLED:
        mon_path = os.path.splitext(log_path)[0] + "_monitor.csv"
        threading.Thread(target=_monitor_capture, args=(run_id, mon_path, {}),
                         daemon=True).start()

    # El ThreadingDetector de vanilla NO crashea limpio: hace aborto mutuo y el hilo que
    # "falla en adquirir" se queda con el permiso del semaforo y lo FILTRA al tirar (asi
    # esta escrito en vanilla, que asume que el juego crashea igual). El PalettedContainer
    # queda envenenado y todo acceso posterior se bloquea PARA SIEMPRE: el pregen se clava
    # con rate ~0.1 y se come el timeout entero. Abortamos al instante para no perder 17 min.
    detector_markers = (
        "Accessing PalettedContainer from multiple threads",
        "Accessing LevelChunkSection from multiple threads",
    )
    # Seguridad anti-cuelgue: si el worldgen no muestra progreso en STALL_SECONDS, se aborta.
    # Cubre los dos modos que ya nos costaron timeouts enteros: (a) el pregen nunca llega a
    # arrancar y (b) arranca y se clava. Un stall no tiene por que costar 17 minutos.
    stall_seconds = float(os.environ.get("ORGANELLIUM_STALL_SECONDS", "90"))
    progress_re = re.compile(r"\[Pregen\]\s+progress=(\d+)/")
    last_progress = None
    last_progress_at = time.time()
    stalled = False
    detected = False
    done_seen = False
    with open(log_path, "w", encoding="utf-8", errors="replace") as f:
        start = time.time()
        try:
            for chunk in proc.stdout:
                f.write(chunk)
                f.flush()
                if not detected and any(m in chunk for m in detector_markers):
                    detected = True
                    print("[FAIL] ThreadingDetector de vanilla: colision de acceso concurrente", flush=True)
                    print("[FAIL] el permiso queda filtrado -> chunk envenenado -> pregen clavado", flush=True)
                    kill_tree(proc)
                    break
                match = progress_re.search(chunk)
                if match:
                    if match.group(1) != last_progress:
                        last_progress = match.group(1)
                        last_progress_at = time.time()
                elif time.time() - last_progress_at > stall_seconds:
                    stalled = True
                    print(f"[FAIL] SIN PROGRESO por {int(time.time() - last_progress_at)}s "
                          f"(ultimo progress={last_progress}); abortando", flush=True)
                    kill_tree(proc)
                    break
                # [DELTA] (2026-10-21) El pregen TERMINO: hay que descargar el JFR con el
                # juego VIVO (despues el teardown de Vulkan lo mata).
                if "[Pregen] DONE" in chunk:
                    done_seen = True
                    jfr_state["stop"] = True
                if time.time() - start > timeout_sec:
                    print("[WARN] timeout duro; matando el arbol del proceso", flush=True)
                    kill_tree(proc)
                    break
        except Exception as e:
            print(f"[WARN] stream error: {e}", flush=True)

    jfr_state["stop"] = True
    proc.wait(timeout=5)
    # [DELTA] (2026-10-21) El JVM del juego NO es hijo del cliente `gradlew` (lo lanza el
    # daemon): sobrevive al kill_tree y sigue renderizando durante la SIGUIENTE corrida
    # (contaminacion de CPU medida). Se mata por el MARCADOR UNICO de esta corrida.
    # ORDEN IMPORTANTE: primero el JVM (suelta el mundo), DESPUES el purge (si no, los
    # ficheros del mundo quedan bloqueados y la SIGUIENTE corrida no abre el mundo).
    kill_marked_game_jvms(run_id)
    time.sleep(3)
    purge_bench_worlds("(pregen)")
    ec = proc.returncode
    if detected:
        print("[FAIL] pregen ABORTADO: huella de concurrencia mal calculada", flush=True)
        return False
    if stalled:
        print("[FAIL] pregen ABORTADO: worldgen atascado", flush=True)
        return False
    # [DELTA] (2026-10-21) CRITERIO DE VALIDEZ = el pregen LLEGO a DONE.
    # El exit code de Gradle miente: el JVM del juego CRASHEA al salir (0xC0000409, el
    # teardown de Vulkan) => Gradle ve "BUILD FAILED" aunque el pregen se completara.
    # (Medido el 2026-10-21: una corrida con DONE completoEra descartada por exit=1.)
    if done_seen:
        print(f"[INFO] pregen OK (DONE en el log; exit de gradle={ec})", flush=True)
        return True
    # Crash esperado de JVM (-1073740791) = OK si dumps existen.
    if ec == -1073740791 or ec == 0:
        print(f"[INFO] pregen OK (exit={ec})", flush=True)
        return True
    print(f"[WARN] pregen termino con exit={ec}", flush=True)
    return False


# =============================================================================
# HARNESS `live` (Lenin F0, 2026-10-16) - generacion NORMAL, runs CORTAS
# =============================================================================
# A diferencia del pregen, NO usa el driver server-side: ese agrega N tickets a nivel 33
# (ChunkLevel.FULL_CHUNK_LEVEL) y APLANA el gradiente de niveles, que es justo la variable que
# el orden usa (lo encontro el smoke de F1.6: "nivel uniforme 31-38, nunca <31").
#
# Aca la demanda la produce el JUGADOR REAL caminando a paso de chunk -> vanilla corre su
# propio PlayerTicketTracker + ticking tracker + propagacion. Diseno:
# docs/architecture/lenin-harness.md.
#
# Linea que emite el harness (glue/LiveBenchmark.report):
#   [LiveBench] ticks=400 mspt p50=1.23 p95=4.56 p99=9.87 max=12.34 | chunks 100 -> 250 (+150)
#             | niveles 31..41 | GRADIENTE OK (11) | hist=31:12 32:48 ...

LIVE_RE = re.compile(
    r"\[LiveBench\] ticks=(\d+) "
    r"mspt p50=([\d.]+) p95=([\d.]+) p99=([\d.]+) max=([\d.]+) "
    r"\| chunks (\d+) -> (\d+) \(\+(-?\d+)\) "
    r"\| niveles (-?\d+)\.\.(-?\d+) "
    r"\| ([^|]+?) "
    r"\| hist=(.*)$",
    # MULTILINE es OBLIGATORIO: sin el, `$` ancla al fin del TEXTO y no de la LINEA. El reporte
    # vive en medio de un log de ~100 KB, asi que el match fallaba EN SILENCIO y la corrida se
    # descartaba como "SIN DONE". Medido: 4 corridas validas excluidas por esto (2026-10-16).
    re.MULTILINE,
)


def parse_live_log(log_path):
    """Parsea el bloque [LiveBench] de una corrida `live`.

    Devuelve la MISMA forma que parse_log: {key: {n, mean, median, min, max, stdev, sum}}.
    Claves: live_ticks, mspt_p50/p95/p99/max, live_chunks_delta, live_level_min/max,
    live_gradient_levels, live_gradient_ok (GATE G1: 1 = gradiente real, 0 = PLANO).
    """
    samples = {}
    try:
        text = Path(log_path).read_text(encoding="utf-8", errors="replace")
    except OSError:
        text = ""
    matches = LIVE_RE.findall(text)
    if matches:
        # La ULTIMA linea manda (si el log acumulara varias corridas).
        (ticks, p50, p95, p99, mx, _c0, _c1, dchunks, lmin, lmax, gate, _hist) = matches[-1]
        samples["live_ticks"] = [float(ticks)]
        samples["mspt_p50"] = [float(p50)]
        samples["mspt_p95"] = [float(p95)]
        samples["mspt_p99"] = [float(p99)]
        samples["mspt_max"] = [float(mx)]
        samples["live_chunks_delta"] = [float(dchunks)]
        samples["live_level_min"] = [float(lmin)]
        samples["live_level_max"] = [float(lmax)]
        # El conteo va en "(N niveles)" / "(N nivel)": NO asumir parentesis de cierre
        # inmediato despues del numero.
        gm = re.search(r"\((\d+)", gate)
        samples["live_gradient_levels"] = [float(gm.group(1)) if gm else 0.0]
        samples["live_gradient_ok"] = [1.0 if "GRADIENTE OK" in gate else 0.0]

    out = {}
    for k, vals in samples.items():
        if not vals:
            out[k] = {"n": 0, "mean": 0, "median": 0, "min": 0, "max": 0, "stdev": 0, "sum": 0}
        else:
            out[k] = {
                "n": len(vals),
                "mean": round(statistics.mean(vals), 3),
                "median": round(statistics.median(vals), 3),
                "min": round(min(vals), 3),
                "max": round(max(vals), 3),
                "stdev": round(statistics.stdev(vals), 3) if len(vals) > 1 else 0,
                "sum": round(sum(vals), 3),
            }
    out["__gateflags"] = {}
    return out


def compute_live_timeout(ticks):
    """Timeout duro para una corrida live: ticks/20 s + margen de arranque.

    [DELTA] (2026-10-26) OVERRIDE: el build en frio del arbol OpenCL tarda minutos y con el
    margen fijo el harness mata la corrida antes de que escriba el .clbin. Con
    ORGANELLIUM_AB_LIVE_TIMEOUT se hace UNA corrida de calentamiento larga.
    """
    forzado = os.getenv("ORGANELLIUM_AB_LIVE_TIMEOUT")
    if forzado:
        return int(forzado)
    return max(300, ticks // 20 + 240)


def run_live(name, extra_args, ticks, step, view, seed, regen, log_path, timeout_sec):
    """Ejecuta una corrida del harness `live` (generacion NORMAL) via gradlew runClient.

    Escribe mode=live ticks=N step=K view=V seed=S en benchmark-request.txt. El autopilot
    abre el mundo, mueve al jugador a paso de chunk y sale al terminar las `ticks` muestreadas.
    """
    lines_req = ["mode=live", f"ticks={ticks}", f"step={step}", f"view={view}", f"seed={seed}"]
    if regen:
        lines_req.append("regen=true")
    write_request_file(lines_req)

    print(f"[INFO] live '{name}' ticks={ticks} step={step} view={view} seed={seed} regen={regen}",
          flush=True)
    print(f"[INFO] extra: {' '.join(extra_args) if extra_args else '(none)'}", flush=True)
    run_id = re.sub(r"[^A-Za-z0-9_.-]", "_", f"{name}_{int(time.time())}")
    _cap = jvm_args_with_marker(extra_args, run_id)
    print(f"[INFO] JVM args: {' '.join(_cap)} [tope CPU {os.environ.get('ORGANELLIUM_CPU_CAP', '6')} + marcador {run_id}]", flush=True)
    print(f"[INFO] timeout: {timeout_sec}s", flush=True)
    print(f"[INFO] log: {log_path}", flush=True)

    proc = subprocess.Popen(
        ["gradlew.bat", ":organellium-neoforge:runClient", "--no-configuration-cache"]
        + jvm_args_with_marker(extra_args, run_id) + extra_args,
        cwd=REPO_ROOT,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        encoding="utf-8",
        errors="replace",
        shell=False,
    )

    # [DELTA] (2026-10-21) Captura del JFR EN VIVO: el JVM del juego CRASHEA al salir
    # (0xC0000409, el teardown de Vulkan) => `dumponexit` no llega a escribir nada
    # (fichero de 0 bytes). Se arranca el JFR por `jcmd` en cuanto aparece el JVM y se
    # descarga cuando el pregen acaba, con el juego todavia vivo.
    jfr_state = {"stop": False, "path": None}
    if JFR_ENABLED:
        jfr_state["path"] = os.path.join(REPO_ROOT, "build", f"jfr_{run_id}.jfr")
        threading.Thread(target=_jfr_capture, args=(run_id, jfr_state), daemon=True).start()

    # [DELTA] (2026-10-26) CPU%/GPU% del juego durante TODA la corrida (escribe el CSV segun
    # avanza; `collect` lo lee al final, asi que no hace falta unir el hilo).
    if MONITOR_ENABLED:
        mon_path = os.path.splitext(log_path)[0] + "_monitor.csv"
        threading.Thread(target=_monitor_capture, args=(run_id, mon_path, {}),
                         daemon=True).start()

    # Mismo guard que el pregen: el ThreadingDetector de vanilla NO crashea limpio (aborto
    # mutuo con el permiso del semaforo filtrado) -> el PalettedContainer queda envenenado y
    # todo acceso posterior se bloquea PARA SIEMPRE. Abortar al instante.
    detector_markers = (
        "Accessing PalettedContainer from multiple threads",
        "Accessing LevelChunkSection from multiple threads",
    )
    # Sin marcador de progreso: la corrida live es CORTA (ticks/20 s), asi que el timeout
    # duro y el detector son la red de seguridad suficiente.
    detected = False
    with open(log_path, "w", encoding="utf-8", errors="replace") as f:
        start = time.time()
        try:
            for chunk in proc.stdout:
                f.write(chunk)
                f.flush()
                if not detected and any(m in chunk for m in detector_markers):
                    detected = True
                    print("[FAIL] ThreadingDetector de vanilla: colision de acceso concurrente", flush=True)
                    kill_tree(proc)
                    break
                if time.time() - start > timeout_sec:
                    print("[WARN] timeout duro; matando el arbol del proceso", flush=True)
                    kill_tree(proc)
                    break
        except Exception as e:
            print(f"[WARN] stream error: {e}", flush=True)

    proc.wait(timeout=5)
    purge_bench_worlds("(live)")
    # [DELTA] (2026-10-21) El JVM del juego sobrevive al kill_tree (lo lanza el daemon).
    kill_marked_game_jvms(run_id)
    ec = proc.returncode
    if detected:
        print("[FAIL] live ABORTADO: huella de concurrencia mal calculada", flush=True)
        return False
    # Crash esperado de JVM (-1073740791) = OK: System.exit del autopilot.
    if ec == -1073740791 or ec == 0:
        print(f"[INFO] live OK (exit={ec})", flush=True)
        return True
    print(f"[WARN] live termino con exit={ec}", flush=True)
    return False


# =============================================================================
# COMPARACION
# =============================================================================


def compare(a_metrics, b_metrics, threshold_pct=5.0):
    """Genera lista de filas para CSV: metric | A_mean | B_mean | delta_abs | delta_pct | verdict."""
    rows = []
    # Metricas donde MENOR es MEJOR (latencias / tiempos)
    latency_keys = [
        ("pregen_elapsed", "s", "Pregen elapsed"),
        ("pregen_ticket_ms", "ms", "Pregen ticket ramp"),
        ("chunk_total_p50", "ms", "Chunk total p50"),
        # Diseccion por proceso (DISSECTION): costo REAL por chunk, no el p50.
        ("phase_work", "s", "PhaseWork total"),
        ("wall_per_chunk", "ms", "wall por chunk"),
        ("phase_surface_mean", "ms", "SURFACE mean"),
        ("phase_features_mean", "ms", "FEATURES mean"),
        ("phase_carvers_mean", "ms", "CARVERS mean"),
        ("phase_structure_starts_mean", "ms", "STRUCTURE_STARTS mean"),
        ("phase_biomes_mean", "ms", "BIOMES mean"),
        ("phase_noise_mean", "ms", "NOISE mean"),
        ("surface_p50", "ms", "SURFACE p50"),
        ("features_p50", "ms", "FEATURES p50"),
        ("carvers_p50", "ms", "CARVERS p50"),
        ("received_to_ready_p50", "ms", "received->ready p50"),
        ("received_to_ready_p99", "ms", "received->ready p99"),
        ("ready_to_scheduled_p50", "ms", "ready->scheduled p50"),
        ("ready_to_scheduled_p99", "ms", "ready->scheduled p99"),
        ("scheduled_to_built_p50", "ms", "scheduled->built p50"),
        ("scheduled_to_built_p99", "ms", "scheduled->built p99"),
        ("e2e_p50", "ms", "e2e p50"),
        ("e2e_p99", "ms", "e2e p99"),
        ("mspt", "ms", "MSPT avg"),
        # Lenin F0 (harness `live`): la COLA es la metrica del producto, no el promedio.
        ("mspt_p50", "ms", "MSPT p50 (live)"),
        ("mspt_p95", "ms", "MSPT p95 (live)"),
        ("mspt_p99", "ms", "MSPT p99 (live)"),
        ("mspt_max", "ms", "MSPT max (live)"),
        ("fastnoise_avg_ms", "ms", "FastNoise avg"),
        # [Pipeline] SONDA SERVER-SIDE (2026-10-20): la latencia REAL del servidor.
        # (Las de Cauce son del cliente: no sirven para decidir sobre el server.)
        ("pipeline_p50_final", "ms", "SERVER request->ready p50"),
        ("pipeline_p95_final", "ms", "SERVER request->ready p95"),
        ("pipeline_p99_final", "ms", "SERVER request->ready p99"),
    ]
    # Metricas donde MAYOR es MEJOR (throughput)
    throughput_keys = [
        ("pregen_rate", " ch/s", "Pregen rate (mean)"),
        ("pregen_final_rate", " ch/s", "Pregen rate (DONE)"),
        ("harness_chunks_per_sec", " ch/s", "Harness chunksPerSec"),
        ("tps", "", "TPS avg"),
        ("parallelism", "", "parallelism (fases concurrentes)"),
        # [Pipeline] server-side: chunks que llegaron a FULL y los que estaban en vuelo.
        ("pipeline_completed_final", "", "SERVER chunks FULL (n)"),
        ("pipeline_inflight_final", "", "SERVER chunks en vuelo"),
    ]
    # Contadores (informativo)
    counter_keys = [
        ("pregen_total", "", "Pregen total chunks"),
        ("offloads", "", "offloads (delta)"),
        ("worker_time", "s", "workerTime (delta)"),
        ("admit_accepted", "", "ADMIT accepted"),
        ("admit_rejected", "", "ADMIT rejected"),
        ("fastnoise_attempts", "", "FastNoise attempts"),
        ("fastnoise_applied", "", "FastNoise applied"),
        ("batching_dispatched", "", "Batching dispatched"),
        ("batching_fallbacks", "", "Batching fallbacks"),
        # Lenin F0 (harness `live`).
        ("live_ticks", "", "Live ticks muestreadas"),
        ("live_chunks_delta", "", "Live chunks generados"),
        ("live_level_min", "", "Live nivel min"),
        ("live_level_max", "", "Live nivel max"),
        ("live_gradient_levels", "", "Live niveles distintos (G1)"),
        ("live_gradient_ok", "", "Live GRADIENTE OK (1=si, 0=PLANO)"),
        # [DELTA] (2026-10-26) El PROCESO del juego durante la corrida (monitor_proceso.ps1).
        # Si CPU y GPU salen bajas con MSPT alto, el cuello es espera; si GPU esta alta y el MSPT
        # tambien, el device esta saturado (por el renderer o por otro proceso).
        ("cpu_pct_media", "%", "CPU juego (media, % maquina)"),
        ("cpu_cores_media", "", "CPU juego (nucleos ocupados)"),
        ("gpu_pct_media", "%", "GPU juego (media, suma motores)"),
        ("gpu_3d_media", "%", "GPU juego (motor 3D)"),
        ("vram_mb_media", "MB", "VRAM juego (media)"),
    ]

    def verdict(delta_pct, lower_is_better):
        """delta_pct = (B - A) / A * 100. Positivo => B > A.

        BUG HISTORICO (corregido 2026-09-19): la rama de throughput estaba INVERTIDA
        (`OK_A` si delta > 0), o sea que toda ganancia de B se etiquetaba como victoria
        de A. Afectaba a pregen_rate, pregen_final_rate, harness_chunks_per_sec y tps,
        y por lo tanto a las secciones "Wins/Losses for B" del reporte.
        """
        if abs(delta_pct) < threshold_pct:
            return "NEUTRAL"
        if lower_is_better:
            return "OK_B" if delta_pct < 0 else "OK_A"
        return "OK_B" if delta_pct > 0 else "OK_A"

    def stat_or_zero(stats, key, stat=None):
        """Estadistico central de una metrica.

        Con 1 corrida (parse_log directo) usa la MEDIA -> comportamiento historico.
        Con >=2 corridas (merge_metrics) usa la MEDIANA entre corridas.
        """
        if not stats:
            return 0
        st = stats.get(key)
        if not st:
            return 0
        if stats.get("__runs", 1) >= 2:
            return st.get("median", 0)
        return st.get("mean", 0)

    for key, unit, label in latency_keys + throughput_keys:
        a_val = stat_or_zero(a_metrics, key)
        b_val = stat_or_zero(b_metrics, key)
        if a_val == 0 and b_val == 0:
            continue
        delta_abs = b_val - a_val
        delta_pct = (delta_abs / a_val * 100) if a_val else 0
        lower_better = key in [k[0] for k in latency_keys]
        rows.append(
            {
                "metric": label,
                "key": key,
                "unit": unit,
                "a_mean": a_val,
                "b_mean": b_val,
                "delta_abs": round(delta_abs, 3),
                "delta_pct": round(delta_pct, 2),
                "verdict": verdict(delta_pct, lower_better),
            }
        )

    for key, unit, label in counter_keys:
        a_val = stat_or_zero(a_metrics, key)
        b_val = stat_or_zero(b_metrics, key)
        if a_val == 0 and b_val == 0:
            continue
        delta_abs = b_val - a_val
        delta_pct = (delta_abs / a_val * 100) if a_val else 0
        rows.append(
            {
                "metric": label,
                "key": key,
                "unit": unit,
                "a_mean": a_val,
                "b_mean": b_val,
                "delta_abs": round(delta_abs, 3),
                "delta_pct": round(delta_pct, 2),
                "verdict": "INFO",
            }
        )
    return rows


def write_csv(rows, path):
    with open(path, "w", encoding="utf-8", newline="") as f:
        f.write("metric,unit,a_mean,b_mean,delta_abs,delta_pct,verdict\n")
        for r in rows:
            f.write(
                f"{r['metric']},{r['unit']},{r['a_mean']},{r['b_mean']},{r['delta_abs']},{r['delta_pct']},{r['verdict']}\n"
            )


def write_report(name, config_a, config_b, rows, path, radius, seed, threshold_pct=5.0,
                 view=DEFAULT_VIEW, repeats=1, extra_sections=None):
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"# A/B Report: {name}\n\n")
        f.write(f"Generated: {datetime.now().isoformat()}\n\n")
        f.write("## Configurations\n\n")
        f.write(f"- **A (baseline)**: `{config_a or '(no flags)'}`\n")
        f.write(f"- **B (treatment)**: `{config_b or '(no flags)'}`\n\n")
        f.write("## Benchmark\n\n")
        f.write("- **Mode**: pregen (vista Chebyshev server-side, sin jugador en movimiento)\n")
        f.write(f"- **Radius**: {radius} chunks ({((2*radius+1)**2)} chunks)\n")
        f.write(f"- **Client view**: {view} chunks (lo que renderiza el cliente durante el test)\n")
        f.write(f"- **Seed**: {seed}\n")
        f.write("- **Metrica primaria**: chunks/segundo (MAYOR es mejor)\n\n")
        f.write("## Results\n\n")
        f.write("| Metric | A | B | dAbs | dPct | Verdict |\n")
        f.write("|---|---|---|---|---|---|\n")
        for r in rows:
            a_str = f"{r['a_mean']}{r['unit']}"
            b_str = f"{r['b_mean']}{r['unit']}"
            delta_str = f"{r['delta_abs']:+}{r['unit']}"
            delta_pct_str = f"{r['delta_pct']:+.1f}%"
            verdict_emoji = {
                "OK_A": "[OK_A]",
                "OK_B": "[OK_B]",
                "NEUTRAL": "[=]",
                "INFO": "[i]",
            }.get(r["verdict"], "?")
            f.write(
                f"| {r['metric']} | {a_str} | {b_str} | {delta_str} | {delta_pct_str} | {verdict_emoji} |\n"
            )
        f.write("\n")
        oks_b = [r for r in rows if r["verdict"] == "OK_B"]
        oks_a = [r for r in rows if r["verdict"] == "OK_A"]
        neutrals = [r for r in rows if r["verdict"] == "NEUTRAL"]
        f.write("## Summary\n\n")
        f.write(f"- Improvements (B better): {len(oks_b)}\n")
        f.write(f"- Regressions (A better): {len(oks_a)}\n")
        f.write(f"- Neutral (within +-{threshold_pct:.0f}%): {len(neutrals)}\n\n")
        if oks_b:
            f.write("### Wins for B:\n\n")
            for r in oks_b:
                f.write(f"- {r['metric']}: {r['delta_pct']:+.1f}% ({r['delta_abs']:+.2f}{r['unit']})\n")
        if oks_a:
            f.write("\n### Losses for B:\n\n")
            for r in oks_a:
                f.write(f"- {r['metric']}: {r['delta_pct']:+.1f}% ({r['delta_abs']:+.2f}{r['unit']})\n")
        f.write(f"\n## Repeticiones\n\n- **--repeats**: {repeats}\n")
        if extra_sections:
            for line in extra_sections:
                f.write(line + "\n")
        f.write("\n## Metodologia\n\n")
        f.write("El pregen es determinista (mundo fijo, seed fija, sin jugador en movimiento),\n")
        f.write("asi que NO tiene el sesgo de orden del viejo test de vuelo. El control es la\n")
        f.write("dispersion min/mediana/max entre repeticiones, no el swap.\n")
        if repeats < 3:
            f.write(f"\n**[AVISO] --repeats={repeats} < 3**: el protocolo del ledger pide 3\n")
            f.write("repeticiones. Con menos, el resultado es SCREENING, no veredicto.\n")


# =============================================================================
# MAIN
# =============================================================================


def parse_extra_args(extra_str):
    """Parsea un string de -D flags separados por espacios."""
    if not extra_str or not extra_str.strip():
        return []
    import shlex
    return shlex.split(extra_str)


def cpu_cap_args(extra_args):
    """TOPE DE CPU de la corrida (decision del General, 2026-10-21).

    POR QUE: el worldgen usa ~2 nucleos (parallelism MEDIDO = 1,99 de 12) porque
    esta atado a la ESTRUCTURA (la barrera de capa), no a la CPU; el resto de la
    CPU la se come el CLIENTE (mesh + render Vulkan) y el GC => la corrida
    saturaba el PC entero (100% de los 12 logicos) mientras el worldgen iba
    al 90% de su techo de 2 hilos.

    QUE HACE: `-XX:ActiveProcessorCount=N` le dice al JVM "tu CPU son N
    logicos" => el pool de fases se dimensiona a min(6, N-2) y el GC tambien.
    El mundo del General queda libre.

    OVERRIDE: `ORGANELLIUM_CPU_CAP=0` lo desactiva; `ORGANELLIUM_CPU_CAP=8`
    lo cambia. Si el config YA trae `organellium.jvm.extra` o un
    `ActiveProcessorCount`, no se pisa nada (el explicito manda).
    """
    cap = os.environ.get("ORGANELLIUM_CPU_CAP", "6").strip()
    if not cap or cap == "0":
        return []
    for a in extra_args:
        if "ActiveProcessorCount" in a or "organellium.jvm.extra" in a:
            return []  # el explicito del experimento manda
    return [f"-Dorganellium.jvm.extra=-XX:ActiveProcessorCount={cap}"]


def normalize_argv(argv):
    """argparse clasifica como OPCION cualquier token que empiece con '-'.

    Por eso `--config-a "-Dorganellium.motor.enabled=true"` (valor SIN espacios)
    falla con "expected one argument": argparse cree que el valor es otra opcion.
    (Con espacios "colaba" por accidente, porque argparse solo trata como
    posicional los tokens con espacio.) Los ejemplos del docstring nunca
    funcionaron por esto.

    Normalizamos la forma separada `--config-a <valor>` a la forma `=`
    (`--config-a=<valor>`), que argparse parsea sin ambiguedad.
    """
    out = []
    i = 0
    while i < len(argv):
        tok = argv[i]
        if tok in ("--config-a", "--config-b") and (i + 1) < len(argv):
            out.append(tok + "=" + argv[i + 1])
            i += 2
            continue
        out.append(tok)
        i += 1
    return out


def main():
    p = argparse.ArgumentParser(
        description="A/B pregen harness para Organellium",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    p.add_argument("--name", required=True, help="Nombre del experimento (sin espacios)")
    # [DELTA] (2026-10-26) UNA SOLA CONFIG (regla del General: <=3 min por test).
    p.add_argument("--only", choices=["a", "b"], default=None,
                   help="Correr SOLO esa config (sin baseline). Para livetest de arranque.")
    # [DELTA] (2026-10-26) TOPE DURO de duracion por corrida. Regla estricta: 180 s.
    p.add_argument("--max-sec", dest="max_sec", type=int, default=180,
                   help="Tope duro de segundos por corrida (default 180 = 3 min)")
    p.add_argument("--config-a", default="", help="Flags -D para baseline")
    p.add_argument("--config-b", default="", help="Flags -D para treatment")
    p.add_argument("--radius", type=int, default=DEFAULT_RADIUS,
                   help=f"Radio Chebyshev en chunks (1..{MAX_RADIUS}, default {DEFAULT_RADIUS})")
    p.add_argument("--view", type=int, default=DEFAULT_VIEW,
                   help="Render distance del CLIENTE durante el pregen (2..32, default "
                        f"{DEFAULT_VIEW}). Decide cuantos chunks del pregen recibe el cliente: "
                        "subirlo demasiado ahoga el worldgen (mismo JVM).")
    p.add_argument("--seed", type=int, default=1024, help="Seed del mundo (default: 1024)")
    p.add_argument("--regen", action="store_true", help="Borrar mundo bench antes de cargar")
    p.add_argument("--repeats", type=int, default=1,
                   help="Corridas por config (default 1). El protocolo del ledger pide 3: "
                        "con menos, el resultado es SCREENING, no veredicto. NO hay --swap: el "
                        "pregen es determinista y no tiene el sesgo de orden del test en "
                        "movimiento; el control es la dispersion min/mediana/max entre repes.")
    p.add_argument("--threshold", type=float, default=5.0,
                   help="Threshold (porcentaje) para declarar cambio real (default: 5)")
    p.add_argument("--reuse-logs", help="Directorio con logs previos para re-analisis (no re-ejecuta)")
    p.add_argument("--out-dir", dest="out", help="Directorio de salida custom")
    # Lenin F0 (2026-10-16): instrumento `live` - generacion NORMAL (demanda de jugador real),
    # runs CORTAS. Ver docs/architecture/lenin-harness.md.
    p.add_argument("--mode", choices=["pregen", "live"], default="pregen",
                   help="Instrumento. `pregen` = throughput con driver server-side (default). "
                        "`live` = generacion NORMAL con demanda de jugador, runs cortas "
                        "(MSPT p50/p95/p99 + latencia, no ch/s).")
    p.add_argument("--ticks", type=int, default=400,
                   help="[mode=live] ticks a muestrear (40..6000, default 400 = ~20 s a 20 TPS).")
    p.add_argument("--step", type=int, default=10,
                   help="[mode=live] cada cuantas ticks la caminata avanza un chunk (default 10).")

    args = p.parse_args(normalize_argv(sys.argv[1:]))
    if args.mode == "pregen" and (args.radius < 1 or args.radius > MAX_RADIUS):
        print(f"[ERROR] --radius debe estar en [1, {MAX_RADIUS}]", file=sys.stderr)
        sys.exit(2)
    if args.view < 2 or args.view > 32:
        print("[ERROR] --view debe estar en [2, 32]", file=sys.stderr)
        sys.exit(2)
    config_a = parse_extra_args(args.config_a)
    config_b = parse_extra_args(args.config_b)

    if args.out:
        out_dir = Path(args.out)
    else:
        ts = datetime.now().strftime("%Y%m%dT%H%M%S")
        out_dir = AB_BASE / f"{ts}_{args.name.replace(' ', '_')}"
    out_dir.mkdir(parents=True, exist_ok=True)

    print(f"[INFO] output dir: {out_dir}")

    # --- Plan de corridas -----------------------------------------------------
    # SIN swap: el pregen es determinista (mundo fijo, seed fija, sin jugador en
    # movimiento), asi que NO tiene el sesgo de orden que si tenia el test de vuelo.
    # El control es la dispersion min/mediana/max entre repeticiones.
    seq = [("a", config_a), ("b", config_b)]
    # [DELTA] (2026-10-26) MODO DE UNA SOLA CONFIG (`--only b`): para comprobar que el motor
    # ARRANCA y sirve no hace falta una baseline; correr A+B duplica el tiempo y el General exige
    # <=3 min por test. Con `--only` el plan tiene una sola corrida y el analisis la reporta.
    if getattr(args, "only", None):
        seq = [s for s in seq if s[0] == args.only]
        if not seq:
            print(f"[ERROR] --only {args.only} no tiene flags (config_{args.only} vacia)",
                  file=sys.stderr)
            sys.exit(1)
    legacy = (args.repeats == 1)

    run_plan = []  # (config_key, order_name, repeat_idx, log_path)
    fingerprints = {}  # (config_key, rep) -> huella del build (blindaje 2)
    # Repes por FUERA y configs por DENTRO -> A y B se INTERCALAN (A,B,A,B,A,B) en vez
    # de correr 3 A seguidos y despues 3 B, que expondria el resultado a drift de la
    # maquina (thermal, JIT, estado del SO).
    for rep in range(1, args.repeats + 1):
        for config_key, _flags in seq:
            if legacy:
                log_path = out_dir / f"config_{config_key}.log"
            else:
                log_path = out_dir / f"config_{config_key}_r{rep}.log"
            run_plan.append((config_key, "run", rep, log_path))

    if args.reuse_logs:
        reuse = Path(args.reuse_logs)
        found = {}
        for config_key in ("a", "b"):
            matches = sorted(reuse.glob(f"config_{config_key}.log")) + \
                sorted(reuse.glob(f"config_{config_key}_*.log"))
            if not matches:
                print(f"[ERROR] reuse-logs: no hay config_{config_key}*.log en {reuse}", file=sys.stderr)
                sys.exit(1)
            found[config_key] = matches
        import shutil
        run_plan = []
        for config_key in ("a", "b"):
            for rep, src in enumerate(found[config_key], start=1):
                dst = out_dir / f"config_{config_key}_r{rep}.log"
                shutil.copy2(src, dst)
                run_plan.append((config_key, "reuse", rep, dst))
        # Con logs reutilizados, el numero de repeticiones es el que HAY, no el default.
        args.repeats = max(len(found["a"]), len(found["b"]))
        print(f"[INFO] logs reutilizados desde {reuse}: A={len(found['a'])} B={len(found['b'])} "
              f"(repeats={args.repeats})")
    else:
        if args.mode == "live":
            timeout_sec = compute_live_timeout(args.ticks) + HARD_KILL_EXTRA_SEC
        else:
            timeout_sec = compute_timeout(args.radius) + HARD_KILL_EXTRA_SEC
        # [DELTA] (2026-10-26) TOPE DURO: ningun test pasa de `--max-sec` (180 s por defecto).
        tope = int(getattr(args, "max_sec", 180) or 180)
        if timeout_sec > tope:
            print(f"[INFO] timeout recortado al tope: {timeout_sec}s -> {tope}s "
                  f"(regla del General: <=3 min por test)", flush=True)
            timeout_sec = tope
        total_runs = len(run_plan)
        print(f"[INFO] plan: {total_runs} corridas (repeats={args.repeats}) mode={args.mode}", flush=True)
        # Blindaje 2: huella del build ANTES de cada corrida (si cambia entre repes, se GRITA).
        for idx, (config_key, order_name, rep, log_path) in enumerate(run_plan, start=1):
            flags = config_a if config_key == "a" else config_b
            fp = build_fingerprint()
            fingerprints[(config_key, rep)] = fp
            print(f"\n[INFO] === corrida {idx}/{total_runs} | config {config_key.upper()} | "
                  f"orden {order_name} | rep {rep}/{args.repeats} | build {fp} | git {git_state()} ===",
                  flush=True)
            run_label = f"{args.name} {config_key.upper()} {order_name} r{rep}"
            if args.mode == "live":
                ok = run_live(run_label, flags, args.ticks, args.step, args.view,
                              args.seed, args.regen, log_path, timeout_sec)
            else:
                ok = run_pregen(run_label, flags, args.radius, args.view,
                                args.seed, args.regen, log_path, timeout_sec)
            if not ok:
                print(f"[WARN] {args.mode} {config_key.upper()} {order_name} r{rep} termino con error; "
                      f"se usa el log parcial", flush=True)

    # --- Parseo + agregacion entre corridas -----------------------------------
    def collect(config_key):
        """Corridas VALIDAS de una config.

        Una corrida SIN DONE no es un dato: es un fallo de arranque (crash de launcher,
        observado 2026-09-19 con EARLYDISPLAY). Contarla como 0 ensucia media y mediana.
        """
        out = []
        skipped = 0
        for (ck, order_name, rep, log_path) in run_plan:
            if ck != config_key:
                continue
            # Validez mode-aware: una corrida SIN DONE no es un dato (fallo de arranque).
            if args.mode == "live":
                m = parse_live_log(log_path)
                valid = bool(m and m.get("live_ticks", {}).get("n"))
            else:
                m = parse_log(log_path)
                valid = bool(m and m.get("pregen_final_rate", {}).get("n"))
            # [DELTA] (2026-10-26) CPU/GPU del PROCESO DEL JUEGO (monitor_proceso.ps1). Va como
            # INFO al lado de la latencia: si el juego no usa CPU ni GPU, el numero de MSPT no
            # significa "el codigo es lento", significa que la maquina estaba ocupada en otra cosa.
            if valid:
                mon = _leer_monitor(os.path.splitext(log_path)[0] + "_monitor.csv")
                if mon:
                    # [DELTA] (2026-10-26) `merge_metrics` espera dicts por clave
                    # ({"mean": ..., "n": ...}): meter numeros planos lo reventaba con
                    # AttributeError: 'int' object has no attribute 'get' (medido: corrida
                    # completa perdida al final por el reporte).
                    for _k, _v in mon.items():
                        m[_k] = {"mean": float(_v), "n": 1}
            if not valid:
                skipped += 1
                print(f"[WARN] corrida {config_key.upper()} r{rep} SIN DONE -> EXCLUIDA del analisis",
                      flush=True)
                continue
            out.append((order_name, rep, m))
        return out, skipped

    runs_a, skipped_a = collect("a")
    runs_b, skipped_b = collect("b")
    # [DELTA] (2026-10-26) MODO DE UNA SOLA CONFIG: si solo se corrio una, se reporta sola (se
    # duplica como referencia para que el informe funcione). Antes esto moria con "una config no
    # tiene corridas validas" y tiraba una corrida COMPLETA por no tener baseline.
    solo = getattr(args, "only", None)
    if solo == "b" and runs_b and not runs_a:
        runs_a = [(n, r, dict(m)) for (n, r, m) in runs_b]
        print("[INFO] --only b: se reporta la config sola (A = copia de B, sin delta)",
              flush=True)
    elif solo == "a" and runs_a and not runs_b:
        runs_b = [(n, r, dict(m)) for (n, r, m) in runs_a]
        print("[INFO] --only a: se reporta la config sola (B = copia de A, sin delta)",
              flush=True)
    if not runs_a or not runs_b:
        print("[ERROR] una config no tiene corridas validas; no hay nada que comparar",
              file=sys.stderr)
        sys.exit(1)

    # Blindaje 1 (2026-10-17): la VALIDEZ de las corridas manda sobre lo SOLICITADO.
    # Antes el veredicto miraba `args.repeats` y firmo "[VEREDICTO VALIDO] 3 repeticiones" con
    # 4 de 6 corridas muertas por un error de compilacion (n real = 1). Se calcula una vez,
    # se GRITA temprano, y lo usan el reporte y el veredicto del protocolo.
    n_a, n_b = len(runs_a), len(runs_b)
    n_min = min(n_a, n_b)
    valid_keys = {("a", rep) for (_o, rep, _m) in runs_a} | {("b", rep) for (_o, rep, _m) in runs_b}
    fps = {fingerprints.get(k, "?") for k in valid_keys}
    print(f"[INFO] corridas VALIDAS: A={n_a} B={n_b} (pedidas {args.repeats}; "
          f"descartadas A={skipped_a} B={skipped_b})", flush=True)
    print(f"[INFO] build(s) de las corridas validas: {sorted(fps)}", flush=True)
    if n_min < 3:
        print(f"[WARN] solo {n_min} corrida(s) valida(s) por config -> NO habra veredicto de "
              f"protocolo (hacen falta 3)", flush=True)
    if len(fps) > 1:
        print(f"[ERROR] BUILDS DISTINTOS entre corridas validas: {sorted(fps)} -> el fuente "
              f"cambio DURANTE el A/B; el resultado NO es comparable", flush=True)

    a_metrics = merge_metrics([m for (_o, _r, m) in runs_a])
    b_metrics = merge_metrics([m for (_o, _r, m) in runs_b])

    with open(out_dir / "config_a_metrics.json", "w", encoding="utf-8") as f:
        json.dump(a_metrics, f, indent=2, ensure_ascii=False)
    with open(out_dir / "config_b_metrics.json", "w", encoding="utf-8") as f:
        json.dump(b_metrics, f, indent=2, ensure_ascii=False)

    rows = compare(a_metrics, b_metrics, threshold_pct=args.threshold)
    write_csv(rows, out_dir / "comparison.csv")

    # --- Diferenciacion del tratamiento: el mixin se aplico REALMENTE? ---------
    # Sin esta senal, "NEUTRAL" y "el mixin nunca se aplico" son INDISTINGUIBLES. Es
    # justo el modo de fallo que ya nos quemo con los 23 flags que no se reenviaban.
    treat_lines = []
    gate_keys = sorted({k for k in list(a_metrics.keys()) + list(b_metrics.keys())
                        if k.startswith("gate_")})
    # Flag asociada a cada gate (la emite el propio log) + que flags pide ESTE experimento.
    gate_flags = {}
    for (_o, _r, m) in runs_a + runs_b:
        gate_flags.update(m.get("__gateflags") or {})
    flags_text = f"{args.config_a or ''} {args.config_b or ''}"
    treat_ok = None
    if gate_keys:
        treat_lines.append("")
        treat_lines.append("| Tratamiento ([MixinGate]) | A | B | Diagnostico |")
        treat_lines.append("|---|---|---|---|")
        treat_ok = True
        for k in gate_keys:
            a_v = a_metrics.get(k, {}).get("median", 0)
            b_v = b_metrics.get(k, {}).get("median", 0)
            flag = gate_flags.get(k, "")
            # Un gate SOLO se juzga si su flag es parte de este experimento. Si no lo es,
            # 0/0 es lo correcto (ese gate no aplica) y NO puede invalidar el A/B.
            relevant = bool(flag) and flag in flags_text
            if not relevant:
                diag = f"INFO: '{flag or '?'}' no es parte de este experimento"
            elif a_v != b_v:
                diag = "DIFERENCIADO (ok)"
            elif b_v == 1.0:
                diag = "IGUAL en ambos: aplicado siempre -> no es un tratamiento"
            else:
                diag = "**SIN APLICAR en B: el resultado NO vale**"
                treat_ok = False
            treat_lines.append(f"| {k} | {a_v:.2f} | {b_v:.2f} | {diag} |")
        if not treat_ok:
            treat_lines.append("")
            treat_lines.append("**[TRATAMIENTO NO APLICADO]**: un flag de ESTE experimento gatea "
                               "un mixin que no dio senal positiva en B. El A/B midio humo.")
    else:
        treat_lines.append("")
        treat_lines.append("**[SIN SENAL DE TRATAMIENTO]**: ningun `[MixinGate]` en los logs. "
                           "Si el tratamiento gatea un mixin, el resultado NO vale.")

    # --- Repeticiones: min / mediana / max -----------------------------------
    rep_lines = []
    rep_lines.append("")
    rep_lines.append(f"**Corridas validas**: A={n_a} B={n_b} (pedidas {args.repeats}; descartadas "
                     f"A={skipped_a} B={skipped_b}) | build(s) de las validas: {sorted(fps)}")
    if args.repeats > 1:
        rep_lines.append("")
        rep_lines.append("| Config | n | rate min | rate mediana | rate max | stdev | elapsed mediana |")
        rep_lines.append("|---|---|---|---|---|---|---|")
        for label, metrics in (("A", a_metrics), ("B", b_metrics)):
            r = metrics.get("pregen_final_rate", {})
            e = metrics.get("pregen_elapsed", {})
            rep_lines.append(
                f"| {label} | {r.get('n', 0)} | {r.get('min', 0)} | {r.get('median', 0)} | "
                f"{r.get('max', 0)} | {r.get('stdev', 0)} | {e.get('median', 0)}s |"
            )

    write_report(args.name, args.config_a, args.config_b, rows, out_dir / "report.txt",
                 radius=args.radius, seed=args.seed, threshold_pct=args.threshold, view=args.view,
                 repeats=args.repeats, extra_sections=treat_lines + rep_lines)

    print(f"\n{'=' * 80}")
    print(f"A/B pregen: {args.name} (radius={args.radius}, repeats={args.repeats})")
    print(f"{'=' * 80}")
    print(f"{'Metric':<28} | {'A':>12} | {'B':>12} | {'d%':>8} | {'Verdict':<8}")
    print(f"{'-' * 28} | {'-' * 12} | {'-' * 12} | {'-' * 8} | {'-' * 8}")
    for r in rows:
        a_str = f"{r['a_mean']:.2f}{r['unit']}" if r['a_mean'] else "n/a"
        b_str = f"{r['b_mean']:.2f}{r['unit']}" if r['b_mean'] else "n/a"
        delta_pct = f"{r['delta_pct']:+.1f}%" if r['delta_pct'] else "n/a"
        print(f"{r['metric']:<28} | {a_str:>12} | {b_str:>12} | {delta_pct:>8} | {r['verdict']:<8}")
    print(f"{'=' * 80}")

    if rep_lines:
        print("\n--- Repeticiones (min / mediana / max) ---")
        for line in rep_lines:
            print(line)
    if treat_lines:
        print("\n--- Tratamiento ([MixinGate]) ---")
        for line in treat_lines:
            print(line)

    print(f"\nOutputs en: {out_dir}")
    print(f"  - config_*.log                         (logs crudos, {len(run_plan)})")
    print("  - config_a_metrics.json, config_b_metrics.json")
    print("  - comparison.csv                       (tabla A vs B)")
    print("  - report.txt                           (resumen legible)")

    # --- Veredicto del PROTOCOLO (no del resultado) --------------------------
    # BLINDAJE 1 (2026-10-17): antes miraba `args.repeats` (las SOLICITADAS). Con 4 de 6 corridas
    # muertas imprimia "[VEREDICTO VALIDO] 3 repeticiones". Ahora manda `n_min` (las VALIDAS).
    # BLINDAJE 2 (2026-10-17): si las corridas validas no son del MISMO build (fuente editado a
    # mitad de vuelo -> el harness recompila entre repes), no hay veredicto posible.
    problems = []
    if args.repeats < 3:
        problems.append(f"--repeats={args.repeats} < 3")
    if args.reuse_logs:
        problems.append("reuse-logs (no hay corridas nuevas)")
    if n_min < 3:
        problems.append(f"corridas VALIDAS por config: A={n_a} B={n_b} (<3)")
    if len(fps) > 1:
        problems.append(f"BUILDS DISTINTOS entre corridas: {sorted(fps)} (fuente editada durante "
                        f"el A/B -> el harness recompila entre repes)")
    if problems:
        print(f"\n[SCREENING, NO VEREDICTO] protocolo incompleto: {'; '.join(problems)}.")
        print("  El ledger (docs/perf/ab-ledger.md) pide 3 repeticiones por config, mismo build.")
    elif treat_ok is not True:
        print("\n[NO DECLARAR GANADOR] sin senal de tratamiento ([MixinGate] ausente o sin "
              "diferenciar): el A/B NO prueba que el tratamiento se aplicara.")
    else:
        print(f"\n[VEREDICTO VALIDO] {n_min} corridas validas por config (pedidas "
              f"{args.repeats}), mismo build {sorted(fps)[0]}, tratamiento diferenciado.")


if __name__ == "__main__":
    main()
