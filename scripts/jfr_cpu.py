#!/usr/bin/env python3
"""Atribucion de CPU por hilo desde un fichero JFR (sin dependencias externas).

USO:  python scripts/jfr_cpu.py build/jfr_<corrida>.jfr [top_n]

Que lee: `jfr print --events jdk.ThreadCPULoad --json` (la carga de CPU por hilo
que el propio JVM mide) y `jfr print --events jdk.ExecutionSample --json` (los
muestreos de pila: quien QUEMA la CPU, no solo quien la tiene).

POR QUE: el `CpuGpuTimelineProfiler` (CSV por segundo) miente: sus deltas por
grupo dan picos imposibles (118 s de CPU en 1 s) y no ve a los hilos del
cliente (los del chunk build). JFR es la verdad del proceso.
"""
import json
import os
import subprocess
import sys
from collections import defaultdict


def jfr_print(jfr_bin, path, event):
    out = subprocess.run([jfr_bin, "print", "--json", "--events", event, path],
                         capture_output=True, text=True, encoding="utf-8", errors="replace")
    if out.returncode != 0:
        print(f"[WARN] jfr print {event} fallo: {out.stderr[:400]}")
        return []
    try:
        return json.loads(out.stdout).get("recording", {}).get("events", [])
    except Exception as e:
        print(f"[WARN] no pude parsear {event}: {e}")
        return []


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 1
    path = sys.argv[1]
    top_n = int(sys.argv[2]) if len(sys.argv) > 2 else 25
    if not os.path.exists(path):
        print(f"[FAIL] no existe {path}")
        return 1
    jfr_bin = os.path.join(os.environ.get("JAVA_HOME", ""), "bin", "jfr")
    if not os.path.exists(jfr_bin):
        jfr_bin = "jfr"

    # --- 1) carga de CPU por hilo (user+system) ---
    load = defaultdict(float)
    samples = defaultdict(int)
    for ev in jfr_print(jfr_bin, path, "jdk.ThreadCPULoad"):
        v = ev.get("values", {})
        thread = v.get("thread", {})
        name = thread.get("name") or "?"
        user = float(v.get("user", 0.0) or 0.0)
        system = float(v.get("system", 0.0) or 0.0)
        load[name] += user + system
        samples[name] += 1

    # --- 2) muestreos de pila: quien esta en el codigo ---
    stacks = defaultdict(int)
    for ev in jfr_print(jfr_bin, path, "jdk.ExecutionSample"):
        v = ev.get("values", {})
        thread = v.get("thread", {})
        name = thread.get("name") or "?"
        st = v.get("stackTrace") or []
        top = ""
        for fr in st[:40]:
            m = fr.get("method") or {}
            cls = (m.get("type") or {}).get("name", "?")
            meth = m.get("name", "?")
            top = f"{cls}.{meth}"
            break
        stacks[(name, top)] += 1

    total = sum(load.values()) or 1.0
    print(f"=== CPU por hilo (total {total:.1f} s de CPU medida) ===")
    for name, secs in sorted(load.items(), key=lambda kv: -kv[1])[:top_n]:
        if secs <= 0:
            continue
        print(f"{secs:9.1f} s  {100*secs/total:5.1f}%  n={samples[name]:5d}  {name}")

    print()
    print("=== HOT SPOTS (muestreos de pila: thread -> primer frame) ===")
    agg = defaultdict(int)
    for (name, top), n in stacks.items():
        agg[(name, top)] += n
    total_samples = sum(stacks.values()) or 1
    for (name, top), n in sorted(agg.items(), key=lambda kv: -kv[1])[:top_n]:
        print(f"{n:6d}  {100*n/total_samples:5.1f}%  {name}  ->  {top}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
