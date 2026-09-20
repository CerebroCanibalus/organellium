#!/usr/bin/env python3
"""
organellium_matrix.py - Leaderboard de throughput por configuracion (pregen).

Traspasa TODAS las mediciones historicas del proyecto al unico test vigente
(pregen de FASE D) para poder compararlas en la misma vara: mismo radio, misma
vista, misma seed, misma maquina. Cada corrida reporta:

  - chunksPerSec (metrica primaria, MAYOR mejor)
  - la DISECCION por proceso que emite OrganelliumPregenDriver al terminar:
      * CUELLO (la fase que mas aporta al camino serial)
      * SERIAL-SUM (techo de 1 hilo con esos costos)
      * parallelism (fases concurrentes promedio; ~1.0 = cuello serial)
      * reparto de trabajo por HILO (revela el serializador)

Salida en build/matrix/<timestamp>/ :
  - <config>.log          log crudo de cada corrida
  - leaderboard.csv       tabla ordenada por chunksPerSec
  - leaderboard.md        tabla legible + diseccion resumida por config

Uso:
  python scripts/organellium_matrix.py --radius 32 --view 8 --regen
  python scripts/organellium_matrix.py --only vanilla,motor,ownScheduling
  python scripts/organellium_matrix.py --list
  python scripts/organellium_matrix.py --repeats 2      (media de N corridas)

REGLA: no comparar numeros entre corridas con distinto --radius o --view.
"""

import argparse
import csv
import re
import statistics
import sys
from datetime import datetime
from pathlib import Path

import organellium_ab as ab

REPO_ROOT = Path(__file__).parent.parent.resolve()
MATRIX_BASE = REPO_ROOT / "build" / "matrix"

# (nombre, flags -D, descripcion). Orden = orden de ejecucion.
EXPERIMENTS = [
    ("vanilla", "", "baseline: sin flags (todo default)"),
    ("motor", "-Dorganellium.motor.enabled=true", "FASE 2.6: safety net de threading"),
    ("ownScheduling", "-Dorganellium.motor.enabled=true -Dorganellium.cyt.ownScheduling=true",
     "ADR 0006: boost de prioridad por currentSyncLoad"),
    ("schedulerDriven", "-Dorganellium.motor.enabled=true -Dorganellium.cyt.schedulerDriven=true",
     "FASE 2.9.B: driver drena el scheduler propio"),
    ("playerPriority", "-Dorganellium.motor.enabled=true -Dorganellium.cyt.schedulerDriven=true "
                       "-Dorganellium.cyt.playerPriority=true",
     "FASE 2.9.C: dispatch ordenado por cercania al jugador"),
    ("threadingOffload", "-Dorganellium.threading.phases=surface,carvers",
     "W2: fases desviadas a pool propio"),
    ("batching", "-Dorganellium.batch.enabled=true", "FASE 2.8.A: batching multi-chunk"),
    ("intraChunk", "-Dorganellium.cyt.intraChunkParallel=true",
     "FASE 2.8.C: BIOMES+NOISE paralelos dentro del chunk"),
    ("gpuRouting", "-Dorganellium.cyt.gpuRouting=true",
     "FASE 2.2.X: racing de BIOMES/NOISE en el AsyncScheduler"),
    ("lithiumPalette", "-Dorganellium.cyt.lithiumPalette=true",
     "FASE C: HashMapPalette reemplazado por FastUtil"),
    ("fastnoiseOn", "-Dorganellium.fastnoise=true", "W3.10: bypass FastNoise ON (default)"),
    ("fastnoiseOff", "-Dorganellium.fastnoise=false", "W3.10: bypass FastNoise OFF (vanilla fill)"),
    ("opensimplexOn", "-Dorganellium.terrain.opensimplex=true",
     "OpenSimplex ON (default)"),
    ("opensimplexOff", "-Dorganellium.terrain.opensimplex=false", "OpenSimplex OFF"),
    ("smoothSendingOn", "-Dorganellium.smoothSending=true", "SmoothChunkSendingRate ON (default)"),
    ("smoothSendingOff", "-Dorganellium.smoothSending=false", "SmoothChunkSendingRate OFF"),
]

DISSECTION_RE = re.compile(r"\[Pregen\] DISSECTION .*")
CUELLO_RE = re.compile(r"\[Pregen\]\s+CUELLO\s+(.+)$")
SERIAL_RE = re.compile(r"SERIAL-SUM\s+mean_ms/chunk=([0-9.]+) -> cap 1 hilo = ([0-9.]+)")
PARALLEL_RE = re.compile(r"parallelism=([0-9.]+)")


def parse_dissection(log_path):
    """Extrae el resumen de la diseccion del log de una corrida."""
    out = {"cuello": "", "serial_ms": 0.0, "cap1thread": 0.0, "parallelism": 0.0, "threads": []}
    if not log_path.exists():
        return out
    with open(log_path, "r", encoding="utf-8", errors="replace") as f:
        in_threads = False
        for line in f:
            m = CUELLO_RE.search(line)
            if m:
                out["cuello"] = m.group(1).strip()
            m = SERIAL_RE.search(line)
            if m:
                out["serial_ms"] = float(m.group(1))
                out["cap1thread"] = float(m.group(2))
            m = PARALLEL_RE.search(line)
            if m and "DISSECTION" in line:
                out["parallelism"] = float(m.group(1))
            if "THREAD" in line and "total_s" in line:
                in_threads = True
                continue
            if in_threads:
                s = line.strip()
                if not s or s.startswith("[Pregen]") and "TECHO" in s:
                    in_threads = False
                    continue
                parts = s.split()
                if len(parts) >= 2 and parts[-1].isdigit():
                    try:
                        out["threads"].append((parts[0], float(parts[-2])))
                    except ValueError:
                        pass
    return out


def main():
    p = argparse.ArgumentParser(description="Leaderboard de throughput por configuracion (pregen)")
    p.add_argument("--radius", type=int, default=32, help="Radio Chebyshev (default 32 para iterar rapido)")
    p.add_argument("--view", type=int, default=ab.DEFAULT_VIEW, help=f"Vista del cliente (default {ab.DEFAULT_VIEW})")
    p.add_argument("--seed", type=int, default=1024)
    p.add_argument("--regen", action="store_true", help="Borrar mundo antes de cada corrida (recomendado)")
    p.add_argument("--repeats", type=int, default=1, help="Corridas por config (media)")
    p.add_argument("--only", help="Lista separada por comas de nombres a correr")
    p.add_argument("--list", action="store_true", help="Listar experimentos y salir")
    p.add_argument("--out-dir", dest="out")
    args = p.parse_args()

    if args.list:
        print(f"{'nombre':<18} flags / descripcion")
        for name, flags, desc in EXPERIMENTS:
            print(f"{name:<18} {flags or '(ninguno)'}")
            print(f"{'':<18} {desc}")
        return

    selected = EXPERIMENTS
    if args.only:
        wanted = {s.strip() for s in args.only.split(",") if s.strip()}
        selected = [e for e in EXPERIMENTS if e[0] in wanted]
        missing = wanted - {e[0] for e in selected}
        if missing:
            print(f"[ERROR] experimentos desconocidos: {', '.join(sorted(missing))}", file=sys.stderr)
            sys.exit(2)

    if args.out:
        out_dir = Path(args.out)
    else:
        ts = datetime.now().strftime("%Y%m%dT%H%M%S")
        out_dir = MATRIX_BASE / ts
    out_dir.mkdir(parents=True, exist_ok=True)

    total_chunks = (2 * args.radius + 1) ** 2
    timeout_sec = ab.compute_timeout(args.radius) + ab.HARD_KILL_EXTRA_SEC
    print(f"[INFO] matrix out={out_dir}")
    print(f"[INFO] radius={args.radius} ({total_chunks} chunks) view={args.view} "
          f"repeats={args.repeats} configs={len(selected)}")
    print(f"[INFO] timeout por corrida: {timeout_sec}s")

    rows = []
    for name, flags, desc in selected:
        rates = []
        diss = None
        for rep in range(args.repeats):
            tag = name if args.repeats == 1 else f"{name}_r{rep + 1}"
            log_path = out_dir / f"{tag}.log"
            extra = ab.parse_extra_args(flags)
            print(f"\n[INFO] === {name} ({rep + 1}/{args.repeats}) flags='{flags or '(ninguno)'}'")
            ok = ab.run_pregen(f"{name} r{rep + 1}", extra, args.radius, args.view,
                               args.seed, args.regen, log_path, timeout_sec)
            if not ok:
                print(f"[WARN] {name} r{rep + 1} termino con error; se usa el log parcial")
            metrics = ab.parse_log(log_path)
            rate = 0.0
            if metrics and metrics.get("pregen_final_rate", {}).get("mean"):
                rate = metrics["pregen_final_rate"]["mean"]
            rates.append(rate)
            if diss is None or rate > 0:
                diss = parse_dissection(log_path)

        mean_rate = statistics.mean(rates) if rates else 0.0
        stdev = statistics.stdev(rates) if len(rates) > 1 else 0.0
        rows.append({
            "config": name,
            "flags": flags or "(ninguno)",
            "chunksPerSec": round(mean_rate, 1),
            "stdev": round(stdev, 1),
            "cuello": diss["cuello"] if diss else "",
            "serial_ms": diss["serial_ms"] if diss else 0.0,
            "cap1thread": diss["cap1thread"] if diss else 0.0,
            "parallelism": diss["parallelism"] if diss else 0.0,
            "desc": desc,
        })

    rows.sort(key=lambda r: r["chunksPerSec"], reverse=True)
    best = rows[0]["chunksPerSec"] if rows else 0.0

    csv_path = out_dir / "leaderboard.csv"
    with open(csv_path, "w", encoding="utf-8", newline="") as f:
        w = csv.DictWriter(f, fieldnames=list(rows[0].keys()) if rows else [])
        w.writeheader()
        for r in rows:
            w.writerow(r)

    md = out_dir / "leaderboard.md"
    with open(md, "w", encoding="utf-8") as f:
        f.write(f"# Organellium throughput leaderboard (pregen)\n\n")
        f.write(f"- Radius: **{args.radius}** chunks ({total_chunks} chunks)\n")
        f.write(f"- Client view: **{args.view}**\n")
        f.write(f"- Seed: {args.seed} | repeats: {args.repeats} | regen: {args.regen}\n")
        f.write(f"- Generated: {datetime.now().isoformat()}\n\n")
        f.write("> No comparar con corridas de distinto radius/view.\n\n")
        f.write("| # | config | chunksPerSec | vs best | stdev | parallelism | cap 1 hilo | CUELLO |\n")
        f.write("|---|---|---|---|---|---|---|---|\n")
        for i, r in enumerate(rows, 1):
            rel = f"{(r['chunksPerSec'] / best - 1) * 100:+.1f}%" if best else "n/a"
            f.write(f"| {i} | `{r['config']}` | **{r['chunksPerSec']}** | {rel} | {r['stdev']} | "
                    f"{r['parallelism']:.2f} | {r['cap1thread']:.1f} | {r['cuello']} |\n")
        f.write("\n## Flags por config\n\n")
        for r in rows:
            f.write(f"- `{r['config']}`: {r['desc']}\n  - flags: `{r['flags']}`\n")

    print(f"\n{'=' * 100}")
    print(f"LEADERBOARD radius={args.radius} view={args.view} ({total_chunks} chunks)")
    print(f"{'=' * 100}")
    print(f"{'#':<3} {'config':<18} {'ch/s':>8} {'vs best':>9} {'stdev':>7} {'par':>5} {'cap1thr':>8}  CUELLO")
    for i, r in enumerate(rows, 1):
        rel = f"{(r['chunksPerSec'] / best - 1) * 100:+.1f}%" if best else "n/a"
        print(f"{i:<3} {r['config']:<18} {r['chunksPerSec']:>8.1f} {rel:>9} {r['stdev']:>7.1f} "
              f"{r['parallelism']:>5.2f} {r['cap1thread']:>8.1f}  {r['cuello']}")
    print(f"{'=' * 100}")
    print(f"Outputs: {csv_path}  |  {md}")


if __name__ == "__main__":
    main()
