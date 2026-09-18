#!/usr/bin/env python3
"""
organellium_ab.py - A/B harness automatizado para Organellium.

Ejecuta 2 vuelos de worldgen (mismo harness, distinto -D flags), parsea los
logs, extrae metricas, y genera reporte CSV + humano-legible.

Output en build/ab/<timestamp>_<name>/ con:
  - config_a.log, config_b.log           (logs crudos)
  - config_a_metrics.json, config_b_metrics.json
  - comparison.csv                       (tabla A vs B + delta)
  - report.txt                           (resumen humano-legible)

Uso:
  python scripts/organellium_ab.py --name "Threading OFF vs ON" \\
      --config-a "-Dorganellium.threading.phases=off" \\
      --config-b "-Dorganellium.threading.phases=surface,carvers" \\
      --dur 30 --seed 1024 --regen

Tambien modo --dry-run con --reuse-logs <dir>: reutiliza logs existentes sin re-ejecutar.

Métricas extraídas (regex-based, ASCII puro):
  - chunk total p50  (server thread, ChunkStepMixin)
  - SURFACE/FEATURES/CARVERS p50 (de phases:)
  - received->ready / ready->scheduled / scheduled->built p50+p99 ([Cauce])
  - e2e p50+p99 ([Cauce])
  - ADMIT accepted/rejected/ratio ([Cauce])
  - TPS avg, MSPT avg ([Harness])
  - offloads N, workerTime Xs ([Threading])
  - FastNoise attempts/applied (W3.10)

Lección aplicada (regla 14): variabilidad entre vuelos es enorme. Aceptar
varianza estadistica: promedios/p50 + delta umbral minimo (default 5%)
para declarar cambio real.

Lección aplicada (regla 14): flags -D deben propagarse al JVM forked.
build.gradle.kts ya tiene systemProperty() explicito; este harness los
agrega via --extra al gradle task.
"""

import argparse
import json
import math
import os
import random
import re
import statistics
import subprocess
import sys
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
AB_BASE = REPO_ROOT / "build" / "ab"


# =============================================================================
# PARSERS DE LOG
# =============================================================================


def parse_log(log_path):
    """Parsea un log de vuelo y retorna dict de metricas agregadas.

    Estrategia: por cada linea relevante, guardar la lista de samples;
    al final, calcular p50/p99/media/desviacion por metrica.
    """
    if not log_path.exists():
        return None

    samples = {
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
        "offloads": [],  # delta per window
        "worker_time": [],  # delta per window
        # W3.10 FastNoise
        "fastnoise_attempts": [],
        "fastnoise_applied": [],
        "fastnoise_avg_ms": [],
        # W-Batching (cuando exista)
        "batching_dispatched": [],
        "batching_fallbacks": [],
    }

    with open(log_path, "r", encoding="utf-8", errors="replace") as f:
        lines = f.readlines()

    last_offloads = 0
    last_worker_time = 0.0
    last_batched = 0
    last_fallbacks = 0

    for line in lines:
        # Chunk total + phases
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
            if mm and key not in [
                x for x in samples["chunk_total_p50"]
            ]:  # evitar duplicacion por linea
                samples[key].append(float(mm.group(1)))

        # [Cauce] latencias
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

        # ADMIT
        mm = re.search(r"ADMIT accepted=(\d+) rejected=(\d+) ratio=([0-9.]+)%", line)
        if mm:
            samples["admit_accepted"].append(int(mm.group(1)))
            samples["admit_rejected"].append(int(mm.group(2)))

        # [Harness] TPS/MSPT
        mm = re.search(r"TPS=([0-9.]+)\s+avg MSPT=([0-9.]+)ms", line)
        if mm:
            samples["tps"].append(float(mm.group(1)))
            samples["mspt"].append(float(mm.group(2)))

        # [Threading] offloads + workerTime (delta per window)
        mm = re.search(r"offloads=(\d+) workerTime=([0-9.]+)s", line)
        if mm:
            cur_offloads = int(mm.group(1))
            cur_worker_time = float(mm.group(2))
            samples["offloads"].append(cur_offloads - last_offloads)
            samples["worker_time"].append(cur_worker_time - last_worker_time)
            last_offloads = cur_offloads
            last_worker_time = cur_worker_time

        # W3.10 FastNoise
        mm = re.search(r"attempts=(\d+) applied=(\d+)", line)
        if mm:
            samples["fastnoise_attempts"].append(int(mm.group(1)))
            samples["fastnoise_applied"].append(int(mm.group(2)))
        mm = re.search(r"avg=([0-9.]+)ms/chunk", line)
        if mm and "FastNoise" in line:
            samples["fastnoise_avg_ms"].append(float(mm.group(1)))

        # W-Batching
        mm = re.search(r"batched=(\d+)", line)
        if mm and "Batching" in line:
            samples["batching_dispatched"].append(int(mm.group(1)))
        mm = re.search(r"fallbacks=(\d+)", line)
        if mm and "Batching" in line:
            samples["batching_fallbacks"].append(int(mm.group(1)))

    # Calcular estadisticas
    out = {}
    for k, vals in samples.items():
        if not vals:
            out[k] = {"n": 0, "mean": 0, "median": 0, "min": 0, "max": 0, "stdev": 0}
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
    return out


def fmt_val(stats, key="mean", unit=""):
    s = stats.get(key, 0)
    return f"{s}{unit}" if s else "n/a"


# =============================================================================
# EJECUCION DE VUELO
# =============================================================================


def gen_teleport_locs(seed, dist=10000, altitude=100):
    """Genera 3 ubicaciones deterministicas basadas en seed.

    Distribuye los puntos en triangulo equilatero alrededor del origen, rotado
    por seed-derived angle. dist=10000 bloques (~30 chunks) entre cada punto
    asegura que cada teleport carga chunks completamente nuevos.

    Misma seed → mismas ubicaciones (A y B comparan mismos chunks).
    """
    rng = random.Random(seed)
    angle = rng.uniform(0.0, 2.0 * math.pi)
    locs = []
    for i in range(3):
        a = angle + i * 2.0 * math.pi / 3.0
        x = int(dist * math.cos(a))
        z = int(dist * math.sin(a))
        locs.append(f"{x},{altitude},{z}")
    return locs


def write_request_file(lines_req):
    """Escribe request file (consume-on-delete)."""
    RUN_DIR.mkdir(parents=True, exist_ok=True)
    if REQUEST_FILE.exists():
        REQUEST_FILE.unlink()
    if OPTIONS_FILE.exists():
        import shutil
        shutil.copy2(OPTIONS_FILE, RUN_DIR / "options.txt")
    REQUEST_FILE.write_text("\n".join(lines_req) + "\n", encoding="ascii")


def run_flight(name, extra_args, mode, dur, seed, regen, stay, log_path, timeout_sec):
    """Ejecuta un vuelo (mode=flight) o teleport (mode=teleport) via gradlew runClient.

    mode=flight: escribe dir=+X dur=N seed=N regen=true
    mode=teleport: escribe mode=teleport loc1=... loc2=... loc3=... stay=N seed=N regen=true
    """
    if mode == "teleport":
        locs = gen_teleport_locs(seed)
        lines_req = [
            "mode=teleport",
            f"seed={seed}",
            f"loc1={locs[0]}",
            f"loc2={locs[1]}",
            f"loc3={locs[2]}",
            f"stay={stay}",
            f"dur={stay * 3 + 6}",  # dur real = 3*stay + 6s settle
        ]
        if regen:
            lines_req.append("regen=true")
        total_dur = stay * 3 + 6
    else:
        lines_req = ["dir=+X", f"dur={dur}", f"seed={seed}"]
        if regen:
            lines_req.append("regen=true")
        total_dur = dur
        locs = None

    write_request_file(lines_req)

    if mode == "teleport":
        print(
            f"[INFO] vuelo '{name}' mode=teleport seed={seed} stay={stay}s locs=[{locs[0]}, {locs[1]}, {locs[2]}]",
            flush=True,
        )
    else:
        print(f"[INFO] vuelo '{name}' mode=flight dur={dur}s seed={seed} regen={regen}", flush=True)
    print(f"[INFO] extra: {' '.join(extra_args) if extra_args else '(none)'}", flush=True)
    print(f"[INFO] log: {log_path}", flush=True)

    # 2. Construir argumentos gradle
    # Proyecto por defecto; el subproyecto organellium-neoforge.
    gradle_args = [":organellium-neoforge:runClient"] + extra_args

    # 3. Timeout duro (gradle + java kill)
    proc = subprocess.Popen(
        ["gradlew.bat"] + gradle_args,
        cwd=REPO_ROOT,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        encoding="utf-8",
        errors="replace",
        shell=False,
    )

    # Stream en vivo al archivo de log
    with open(log_path, "w", encoding="utf-8", errors="replace") as f:
        start = time.time()
        try:
            for chunk in proc.stdout:
                f.write(chunk)
                f.flush()
                if time.time() - start > timeout_sec:
                    print("[WARN] timeout duro; matando JVM", flush=True)
                    proc.kill()
                    break
        except Exception as e:
            print(f"[WARN] stream error: {e}", flush=True)

    proc.wait(timeout=5)
    ec = proc.returncode
    # Crash esperado de JVM (-1073740791) = OK si dumps existen
    if ec == -1073740791 or ec == 0:
        print(f"[INFO] vuelo OK (exit={ec})", flush=True)
        return True
    print(f"[WARN] vuelo termino con exit={ec}", flush=True)
    return False


# =============================================================================
# COMPARACION
# =============================================================================


def compare(a_metrics, b_metrics, threshold_pct=5.0):
    """Genera lista de filas para CSV: metric | A_mean | B_mean | delta_abs | delta_pct | verdict."""
    rows = []
    # Metricas donde MENOR es MEJOR (latencias)
    latency_keys = [
        ("chunk_total_p50", "ms", "Chunk total p50"),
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
        ("fastnoise_avg_ms", "ms", "FastNoise avg"),
    ]
    # Metricas donde MAYOR es MEJOR (throughput)
    throughput_keys = [
        ("tps", "", "TPS avg"),
    ]
    # Contadores (informativo)
    counter_keys = [
        ("offloads", "", "offloads (delta)"),
        ("worker_time", "s", "workerTime (delta)"),
        ("admit_accepted", "", "ADMIT accepted"),
        ("admit_rejected", "", "ADMIT rejected"),
        ("fastnoise_attempts", "", "FastNoise attempts"),
        ("fastnoise_applied", "", "FastNoise applied"),
        ("batching_dispatched", "", "Batching dispatched"),
        ("batching_fallbacks", "", "Batching fallbacks"),
    ]

    def verdict(delta_pct, lower_is_better):
        """Devuelve OK_B / OK_A / NEUTRAL."""
        if abs(delta_pct) < threshold_pct:
            return "NEUTRAL"
        if lower_is_better:
            return "OK_B" if delta_pct < 0 else "OK_A"
        else:
            return "OK_A" if delta_pct > 0 else "OK_B"

    def stat_or_zero(stats, key, stat="mean"):
        return stats.get(key, {}).get(stat, 0) if stats else 0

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
    """Escribe CSV con header + filas."""
    with open(path, "w", encoding="utf-8", newline="") as f:
        f.write("metric,unit,a_mean,b_mean,delta_abs,delta_pct,verdict\n")
        for r in rows:
            f.write(
                f"{r['metric']},{r['unit']},{r['a_mean']},{r['b_mean']},{r['delta_abs']},{r['delta_pct']},{r['verdict']}\n"
            )


def write_report(name, config_a, config_b, rows, path, mode="teleport", stay=10, seed=1024, locs=None):
    """Escribe reporte humano-legible."""
    with open(path, "w", encoding="utf-8") as f:
        f.write(f"# A/B Report: {name}\n\n")
        f.write(f"Generated: {datetime.now().isoformat()}\n\n")
        f.write(f"## Configurations\n\n")
        f.write(f"- **A (baseline)**: `{config_a or '(no flags)'}`\n")
        f.write(f"- **B (treatment)**: `{config_b or '(no flags)'}`\n\n")
        f.write(f"## Benchmark\n\n")
        f.write(f"- **Mode**: {mode}\n")
        if mode == "teleport" and locs:
            f.write(f"- **Stay**: {stay}s per location (total {stay*3 + 6}s incl. 6s settle)\n")
            f.write(f"- **Locations**: {locs}\n")
        else:
            f.write(f"- **Duration**: {stay}s\n")
        f.write(f"- **Seed**: {seed}\n\n")
        f.write(f"## Results\n\n")
        f.write(f"| Metric | A | B | dAbs | dPct | Verdict |\n")
        f.write(f"|---|---|---|---|---|---|\n")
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
        # Resumen
        oks_b = [r for r in rows if r["verdict"] == "OK_B"]
        oks_a = [r for r in rows if r["verdict"] == "OK_A"]
        neutrals = [r for r in rows if r["verdict"] == "NEUTRAL"]
        f.write(f"## Summary\n\n")
        f.write(f"- Improvements (B better): {len(oks_b)}\n")
        f.write(f"- Regressions (A better): {len(oks_a)}\n")
        f.write(f"- Neutral (within ±5%): {len(neutrals)}\n\n")
        if oks_b:
            f.write(f"### Wins for B:\n\n")
            for r in oks_b:
                f.write(f"- {r['metric']}: {r['delta_pct']:+.1f}% ({r['delta_abs']:+.2f}{r['unit']})\n")
        if oks_a:
            f.write(f"\n### Losses for B:\n\n")
            for r in oks_a:
                f.write(f"- {r['metric']}: {r['delta_pct']:+.1f}% ({r['delta_abs']:+.2f}{r['unit']})\n")


# =============================================================================
# MAIN
# =============================================================================


def parse_extra_args(extra_str):
    """Parsea un string de -D flags separados por espacios."""
    if not extra_str or not extra_str.strip():
        return []
    # Tokenizar respetando quotes (basico)
    import shlex
    if sys.platform == "win32":
        # shlex en Windows maneja quotes
        return shlex.split(extra_str.replace('"', '"'))
    return shlex.split(extra_str)


def main():
    p = argparse.ArgumentParser(
        description="A/B harness automatizado para Organellium",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    p.add_argument("--name", required=True, help="Nombre del experimento (sin espacios)")
    p.add_argument("--config-a", default="", help="Flags -D para baseline (ej: '-Dorganellium.threading.phases=off')")
    p.add_argument("--config-b", default="", help="Flags -D para treatment")
    p.add_argument("--dur", type=int, default=30, help="Duracion del vuelo en segundos (default: 30, solo mode=flight)")
    p.add_argument("--mode", choices=["flight", "teleport"], default="teleport",
                   help="Modo del benchmark: 'teleport' (3 ubicaciones fijas, default, mas estable) o 'flight' (vuelo recto como antes)")
    p.add_argument("--stay", type=int, default=10, help="Segundos en cada ubicacion (default: 10, solo mode=teleport)")
    p.add_argument("--seed", type=int, default=1024, help="Seed del mundo (default: 1024)")
    p.add_argument("--regen", action="store_true", help="Borrar mundo bench antes de cargar")
    p.add_argument(
        "--threshold",
        type=float,
        default=5.0,
        help="Threshold (porcentaje) para declarar cambio real (default: 5)",
    )
    p.add_argument("--reuse-logs", help="Directorio con logs previos para re-analisis (no re-ejecuta)")
    p.add_argument("--out-dir", dest="out", help="Directorio de salida custom (default: build/ab/<timestamp>_<name>)")

    args = p.parse_args()
    config_a = parse_extra_args(args.config_a)
    config_b = parse_extra_args(args.config_b)

    # Directorio de salida
    if args.out:
        out_dir = Path(args.out)
    else:
        ts = datetime.now().strftime("%Y%m%dT%H%M%S")
        out_dir = AB_BASE / f"{ts}_{args.name.replace(' ', '_')}"
    out_dir.mkdir(parents=True, exist_ok=True)

    print(f"[INFO] output dir: {out_dir}")

    # Modo reuse-logs: saltar ejecucion
    if args.reuse_logs:
        reuse = Path(args.reuse_logs)
        if not (reuse / "config_a.log").exists() or not (reuse / "config_b.log").exists():
            print(f"[ERROR] reuse-logs: faltan config_a.log o config_b.log en {reuse}", file=sys.stderr)
            sys.exit(1)
        # Copiar logs al out_dir
        import shutil
        for f in ["config_a.log", "config_b.log"]:
            src = reuse / f
            dst = out_dir / f
            shutil.copy2(src, dst)
        print(f"[INFO] logs reutilizados desde {reuse}")
    else:
        # Ejecutar vuelo A (dur real depende del mode).
        # Margen de startup: medido en esta maquina ~25s (mod loading + carga de
        # mundo) antes de que arranque el benchmark. Con +30 el vuelo teleport
        # (3*stay+6) se pasaba por poco y el harness mataba al cliente JUSTO al
        # terminar -> ventanas de medicion distintas e invalidas. +75 da aire.
        STARTUP_MARGIN_SEC = 75
        if args.mode == "teleport":
            timeout_sec = args.stay * 3 + 6 + STARTUP_MARGIN_SEC
            actual_dur = args.stay * 3 + 6
        else:
            timeout_sec = args.dur + STARTUP_MARGIN_SEC
            actual_dur = args.dur
        log_a = out_dir / "config_a.log"
        log_b = out_dir / "config_b.log"
        if not run_flight(
            f"{args.name} A",
            config_a,
            args.mode,
            actual_dur,
            args.seed,
            args.regen,
            args.stay,
            log_a,
            timeout_sec,
        ):
            print("[WARN] vuelo A termino con error; continuando con parseo parcial", flush=True)
        if not run_flight(
            f"{args.name} B",
            config_b,
            args.mode,
            actual_dur,
            args.seed,
            args.regen,
            args.stay,
            log_b,
            timeout_sec,
        ):
            print("[WARN] vuelo B termino con error; continuando con parseo parcial", flush=True)

    # Parsear logs
    a_metrics = parse_log(out_dir / "config_a.log")
    b_metrics = parse_log(out_dir / "config_b.log")

    # Guardar metricas JSON
    with open(out_dir / "config_a_metrics.json", "w", encoding="utf-8") as f:
        json.dump(a_metrics, f, indent=2, ensure_ascii=False)
    with open(out_dir / "config_b_metrics.json", "w", encoding="utf-8") as f:
        json.dump(b_metrics, f, indent=2, ensure_ascii=False)

    # Comparar y generar outputs
    rows = compare(a_metrics, b_metrics, threshold_pct=args.threshold)
    write_csv(rows, out_dir / "comparison.csv")
    # Compute locs para report (si modo teleport).
    locs = gen_teleport_locs(args.seed) if args.mode == "teleport" else None
    write_report(args.name, args.config_a, args.config_b, rows, out_dir / "report.txt",
                 mode=args.mode, stay=args.stay, seed=args.seed, locs=locs)

    # Print resumen a stdout
    print(f"\n{'=' * 80}")
    print(f"A/B: {args.name}")
    print(f"{'=' * 80}")
    print(f"{'Metric':<28} | {'A':>10} | {'B':>10} | {'d%':>7} | {'Verdict':<8}")
    print(f"{'-' * 28} | {'-' * 10} | {'-' * 10} | {'-' * 7} | {'-' * 8}")
    for r in rows:
        a_str = f"{r['a_mean']:.2f}{r['unit']}" if r['a_mean'] else "n/a"
        b_str = f"{r['b_mean']:.2f}{r['unit']}" if r['b_mean'] else "n/a"
        delta_pct = f"{r['delta_pct']:+.1f}%" if r['delta_pct'] else "n/a"
        print(f"{r['metric']:<28} | {a_str:>10} | {b_str:>10} | {delta_pct:>7} | {r['verdict']:<8}")
    print(f"{'=' * 80}")
    print(f"\nOutputs en: {out_dir}")
    print(f"  - config_a.log, config_b.log          (logs crudos)")
    print(f"  - config_a_metrics.json, config_b_metrics.json")
    print(f"  - comparison.csv                       (tabla A vs B)")
    print(f"  - report.txt                           (resumen legible)")


if __name__ == "__main__":
    main()
