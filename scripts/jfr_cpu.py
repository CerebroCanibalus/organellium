#!/usr/bin/env python3
"""Atribucion de CPU por hilo desde un fichero JFR (sin dependencias externas).

USO:  python scripts/jfr_cpu.py build/jfr_<corrida>.jfr [top_n]

Que lee:
  - `jdk.ExecutionSample`: los MUESTREOS de pila (cada uno ~10-20 ms). El numero
    de muestreos por hilo es PROPORCIONAL a su tiempo de CPU => es la atribucion
    real de quien quema la CPU (con su metodo hot).
  - `jdk.ThreadCPULoad`: la carga de CPU por hilo que mide el propio JVM
    (`user`/`system` son FRACCIONES del intervalo, no segundos).

POR QUE JFR y no el `CpuGpuTimelineProfiler`: el profiler CSV (delta de
`getThreadCpuTime` por grupo de prefijos) da picos IMPOSIBLES (118 s de CPU en
1 s) y no ve a los hilos del cliente => miente. JFR es la verdad del proceso.

LANDMINES:
  - En el JSON del `jfr print` el hilo de `ExecutionSample` esta en
    `values.sampledThread` y el de `ThreadCPULoad` en `values.eventThread`
    (NO en `values.thread`).
  - `stackTrace` es un DICT {"frames":[...]}, no una lista.
  - Sin `--stack-depth 1` el volcado JSON de 14.000 muestras tarda > 5 min.
"""
import json
import os
import subprocess
import sys
from collections import defaultdict
from datetime import datetime


def jfr_print(jfr_bin, path, event, stack_depth=1):
    """Vuelca los eventos de un fichero JFR a JSON (cacheado junto al .jfr)."""
    cache = os.path.join(os.path.dirname(path), "_json_" + event + ".json")
    if not os.path.exists(cache):
        out = subprocess.run([jfr_bin, "print", "--json", "--events", event,
                              "--stack-depth", str(stack_depth), path],
                             capture_output=True, text=True, encoding="utf-8",
                             errors="replace")
        if out.returncode != 0:
            print(f"[WARN] jfr print {event} fallo: {out.stderr[:400]}")
            return []
        try:
            with open(cache, "w", encoding="utf-8") as fh:
                fh.write(out.stdout)
        except OSError as e:
            print(f"[WARN] no pude cachear {event}: {e}")
    try:
        with open(cache, encoding="utf-8", errors="replace") as fh:
            return json.load(fh).get("recording", {}).get("events", [])
    except Exception as e:
        print(f"[WARN] no pude parsear {event}: {e}")
        return []


def _thread_name(values, key):
    t = values.get(key) or {}
    return t.get("javaName") or t.get("osName") or "?"


def _parse_time(s):
    try:
        return datetime.fromisoformat(s)
    except Exception:
        return None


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
        jfr_bin += ".exe" if os.name == "nt" else ""
    if not os.path.exists(jfr_bin):
        jfr_bin = "jfr"

    # --- 1) ATRIBUCION POR MUESTREOS (la fiable) ---
    per_thread = defaultdict(int)
    hot = defaultdict(int)
    for ev in jfr_print(jfr_bin, path, "jdk.ExecutionSample"):
        v = ev.get("values", {})
        name = _thread_name(v, "sampledThread")
        per_thread[name] += 1
        st = v.get("stackTrace") or {}
        frames = st.get("frames") if isinstance(st, dict) else st
        top = "?"
        for fr in (frames or [])[:40]:
            m = fr.get("method") or {}
            cls = (m.get("type") or {}).get("name", "?")
            top = f"{cls}.{m.get('name', '?')}"
            break
        hot[(name, top)] += 1

    total = sum(per_thread.values()) or 1
    print(f"=== CPU POR HILO (muestreos JFR: {total} muestras) ===")
    for name, n in sorted(per_thread.items(), key=lambda kv: -kv[1])[:top_n]:
        if n <= 0:
            continue
        print(f"{n:7d}  {100*n/total:5.1f}%  {name}")

    # --- 2) CARGA DE CPU DECLARADA POR EL JVM (fracciones de intervalo) ---
    loads = []
    for ev in jfr_print(jfr_bin, path, "jdk.ThreadCPULoad"):
        v = ev.get("values", {})
        t = _parse_time(v.get("startTime", ""))
        frac = float(v.get("user", 0.0) or 0.0) + float(v.get("system", 0.0) or 0.0)
        loads.append((t, _thread_name(v, "eventThread"), frac))
    if len(loads) >= 2:
        times = sorted(t for t, _, _ in loads if t)
        deltas = [(times[i + 1] - times[i]).total_seconds() for i in range(len(times) - 1)]
        deltas = [d for d in deltas if d > 0]
        mean_iv = sum(deltas) / len(deltas) if deltas else 1.0
        agg = defaultdict(float)
        for _, name, frac in loads:
            agg[name] += frac
        # cada fraccion es del intervalo => CPU(s) = suma(frac) * intervalo medio
        cpu_total = sum(agg.values()) * mean_iv or 1.0
        print()
        print(f"=== CARGA DE CPU DECLARADA (intervalo medio {mean_iv:.2f}s, "
              f"total {cpu_total:.1f} s) ===")
        for name, frac in sorted(agg.items(), key=lambda kv: -kv[1])[:top_n]:
            if frac <= 0:
                continue
            print(f"{frac*mean_iv:8.1f} s  {100*frac*mean_iv/cpu_total:5.1f}%  {name}")

    # --- 3) HOT SPOTS ---
    print()
    print("=== HOT SPOTS (muestreos: hilo -> primer frame) ===")
    for (name, top), n in sorted(hot.items(), key=lambda kv: -kv[1])[:top_n]:
        print(f"{n:6d}  {100*n/total:5.1f}%  {name}  ->  {top}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
