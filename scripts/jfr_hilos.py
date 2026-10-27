# [DELTA] (2026-10-27) Radiografia de hilos de un .jfr: QUE hace cada hilo del pool de
# worldgen mientras la ola camina. Pregunta que responde (discriminatorio S3-h):
#   - workers APARCADOS en takeTasks/mailbox  -> el suministro es el cuello (metronomo/main)
#   - workers CAMINANDO pasos (fill/features)  -> hay trabajo real; parallelism 1.0 = cascade
#   - workers BLOQUEADOS en monitor/synchronized -> lock compartido (el organo que falta)
# Uso: python scripts/jfr_hilos.py build/jfr_<run>.jfr [filtro-hilo]
# Sin dependencias: delega en `jfr print --events ...` del JDK y agrega aqui. (mu_ mu)
import io
import os
import re
import subprocess
import sys
from collections import Counter

def java_home_bin():
    jh = os.environ.get("JAVA_HOME", "")
    cand = os.path.join(jh, "bin", "jfr.exe")
    if os.path.exists(cand):
        return cand
    return "jfr"

EVENTS = ("jdk.ExecutionSample,jdk.ThreadPark,jdk.JavaMonitorEnter,"
          "jdk.NativeMethodSample,jdk.VirtualizationSample")

def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    jfr_file = sys.argv[1]
    hilo_filtro = sys.argv[2] if len(sys.argv) > 2 else r"(worldgen|organellium-sched|Server thread|Render thread)"
    jfr_bin = java_home_bin()
    out = subprocess.run([jfr_bin, "print", "--events", EVENTS, jfr_file],
                         capture_output=True, text=True, timeout=600)
    if out.returncode != 0:
        print("jfr print fallo:", out.stderr[:400])
        return 1
    txt = out.stdout
    # Los eventos empiezan con "jdk.XXX {" y el hilo va en sampledThread / thread = "..."
    por_hilo = {}
    tipo_de = {}
    cur_type = None
    cur_thread = None
    top_frame = None
    n = 0
    for ln in txt.splitlines():
        m = re.match(r"^jdk\.(\w+) \{", ln)
        if m:
            # flush del anterior
            if cur_type and cur_thread and top_frame and re.search(hilo_filtro, cur_thread):
                key = (cur_type, cur_thread)
                por_hilo.setdefault(key, Counter())[top_frame] += 1
            cur_type = m.group(1)
            cur_thread = None
            top_frame = None
            continue
        if ln.startswith("@ ") or ln == "}":
            if cur_type and cur_thread and top_frame and re.search(hilo_filtro, cur_thread):
                key = (cur_type, cur_thread)
                por_hilo.setdefault(key, Counter())[top_frame] += 1
                tipo_de[key] = cur_type
            cur_type = None if ln == "}" else cur_type
            if ln == "}":
                top_frame = None
            continue
        mt = re.search(r'(?:sampledThread|thread)\s*=\s*"([^"]+)"', ln)
        if mt and cur_thread is None:
            cur_thread = mt.group(1)
            continue
        mf = re.match(r"^\s+([\w\.$]+\([^)]*\))\s*$", ln)
        if mf and cur_thread and top_frame is None:
            fr = mf.group(1)
            # el primer frame NO-jdk/javax suele ser el que explica el estado real
            if not fr.startswith(("java.", "jdk.", "sun.", "com.mojang.util")):
                top_frame = fr
            elif top_frame is None and len(fr) < 90:
                top_frame = fr
        n += 1
    print("eventos analizados ~", n)
    if not por_hilo:
        print("nada (filtro o formato)")
        return 0
    for (typ, thr), ctr in sorted(por_hilo.items(),
                                  key=lambda kv: -sum(kv[1].values())):
        tot = sum(ctr.values())
        if tot < 5:
            continue
        print("\n== %s | %s (muestra %d)" % (typ, thr, tot))
        for frame, c in ctr.most_common(6):
            print("   %4d  %s" % (c, frame))
    return 0

if __name__ == "__main__":
    sys.exit(main())
