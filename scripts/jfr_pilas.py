# [DELTA] (2026-10-28) Radiografia PROFUNDA de un hilo en un .jfr: agrega la PILA COMPLETA de cada
# NativeMethodSample/ExecutionSample, no solo el frame superior (jfr_hilos.py agrega el top).
# Pregunta que responde: cuando 'main' esta en JNI.invokeV, QUE codigo Java lo llamo.
# Uso: python scripts/jfr_pilas.py build/jfr_<run>.jfr main [TopN]
import os
import re
import subprocess
import sys
from collections import Counter

# Profundidad de pila que forma la clave de agrupacion (6 = el frame util; 10+ = quien lo llamo)
PROF_DEPTH = 6


def java_home_bin():
    jh = os.environ.get("JAVA_HOME", "")
    cand = os.path.join(jh, "bin", "jfr.exe" if os.name == "nt" else "jfr")
    return cand if os.path.exists(cand) else "jfr"


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    jfr_file = sys.argv[1]
    hilo = sys.argv[2] if len(sys.argv) > 2 else "main"
    topn = int(sys.argv[3]) if len(sys.argv) > 3 else 6

    global PROF_DEPTH
    PROF_DEPTH = int(sys.argv[4]) if len(sys.argv) > 4 else 6

    out = subprocess.run([java_home_bin(), "print",
                          "--events", "jdk.NativeMethodSample,jdk.ExecutionSample",
                          "--stack-depth", "24", jfr_file],
                         capture_output=True, text=True, errors="replace", timeout=1800)
    if out.returncode != 0:
        print("jfr print fallo:", (out.stderr or "")[:500])
        return 1

    pilas = Counter()
    tipo_de = {}
    bloque = []
    en_evento = False

    for linea in out.stdout.splitlines():
        s = linea.strip()
        if s.startswith("jdk.") and s.endswith("{"):
            if bloque:
                _cerrar(bloque, pilas, tipo_de, hilo)
            bloque = []
            en_evento = True
            tipo = s.split()[0]
            bloque.append(("__tipo__", tipo))
            continue
        if not en_evento:
            continue
        if s == "}":
            _cerrar(bloque, pilas, tipo_de, hilo)
            bloque = []
            en_evento = False
            continue
        m = re.match(r'^(?:sampledThread|eventThread|thread)\s*=\s*"([^"]*)"', s)
        if m:
            bloque.append(("__hilo__", m.group(1)))
            continue
        m = re.match(r"^([\w.$<>]+)\(([^)]*)\)\s+line:\s*(\d+)", s)
        if m:
            bloque.append((m.group(1), m.group(2), m.group(3)))
            continue
        m = re.match(r"^([\w.$<>]+)\(([^)]*)\)\s*$", s)
        if m:
            bloque.append((m.group(1), m.group(2), ""))

    if bloque:
        _cerrar(bloque, pilas, tipo_de, hilo)

    total = sum(pilas.values())
    print("muestras de '%s': %d\n" % (hilo, total))
    for (tipo, pila), n in pilas.most_common(topn):
        print("== %s  x%d" % (tipo, n))
        for f in pila:
            print("   " + f)
        print()
    return 0


def _cerrar(bloque, pilas, tipo_de, hilo):
    tipo = None
    h = None
    frames = []
    for t in bloque:
        if t[0] == "__tipo__":
            tipo = t[1]
        elif t[0] == "__hilo__":
            h = t[1]
        else:
            frames.append(t)

    if h != hilo or not frames:
        return

    # frames: [top, ..., bottom] -> clave = top 6 (donde esta el trabajo)
    clave = tuple("%s(%s):%s" % (f[0], f[1], f[2]) for f in frames[:PROF_DEPTH])
    pilas[(tipo, clave)] += 1
    tipo_de[clave] = frames


if __name__ == "__main__":
    sys.exit(main())