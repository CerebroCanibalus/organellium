# [DELTA] MERMA meta 2 (2026-12-22): coste de dibujo por chunk <= 50 %. (o_-)
#
# Uso: python scripts/meta2_merma.py <log_sin_dibujo> <log_con_dibujo>
# Empareja las lineas `GPU fases` y `[merma] frame` del barrido (BARRIDO INICIO..FIN) y calcula
# coste MERMA por chunk (delta GPU / (teselas*64)) contra coste vanilla por seccion.
# ASCII puro. (o_-)
import re
import statistics
import sys


def parse(path):
    lines = open(path, encoding="utf-8", errors="replace").read().splitlines()
    start = end = None
    for i, l in enumerate(lines):
        if "BARRIDO INICIO" in l:
            start = i
        if "BARRIDO FIN" in l:
            end = i
    if start is None:
        start = 0
    if end is None:
        end = len(lines) - 1
    fases, fr, fps, p50 = [], [], [], []
    for l in lines[start:end + 1]:
        m = re.search(r"GPU fases: preCampo=([0-9.]+)ms campo=([0-9.]+)ms opaco=([0-9.]+)ms "
                      r".*?translucido=([0-9.]+)ms", l)
        if m:
            fases.append((float(m.group(3)), float(m.group(4))))
        m2 = re.search(r"\[merma\] frame=\d+ vista=\d+ tiles=\d+ con_malla=\d+ visibles=(\d+) "
                       r"secV=(\d+) en_cola=\d+ listos=\d+ quads=(\d+)", l)
        if m2:
            fr.append((int(m2.group(1)), int(m2.group(2)), int(m2.group(3))))
        m3 = re.search(r"\[perfil\] [0-9.]+s frames=\d+ fps=(\d+) \| p50=([0-9.]+)", l)
        if m3:
            fps.append(int(m3.group(1)))
            p50.append(float(m3.group(2)))
    return fases, fr, fps, p50


def main():
    if len(sys.argv) < 3:
        print("uso: python scripts/meta2_merma.py <log_sin> <log_con>")
        return 2
    sa, sb = sys.argv[1], sys.argv[2]
    a = parse(sa)
    b = parse(sb)
    if not a[0] or not b[0]:
        print("faltan lineas GPU fases en el barrido")
        return 1
    n = min(len(a[0]), len(b[0]))
    deltas = [(b[0][i][0] + b[0][i][1]) - (a[0][i][0] + a[0][i][1]) for i in range(n)]
    sin_tot = statistics.mean(x + y for x, y in a[0])
    con_tot = statistics.mean(x + y for x, y in b[0])
    secv = statistics.mean(x[1] for x in a[1]) if a[1] else 0.0
    tiles = statistics.mean(x[0] for x in b[1]) if b[1] else 0.0
    chunks = tiles * 64.0
    if chunks <= 0 or secv <= 0:
        print("faltan visibles/secV en [merma] frame")
        return 1
    merma_chunk = statistics.mean(deltas) / chunks
    vanilla_sec = sin_tot / secv
    ratio = 100.0 * merma_chunk / vanilla_sec
    print("sin: opaco+translucido=%.3f ms  secV=%.1f  fps=%s" % (sin_tot, secv, a[2]))
    print("con: opaco+translucido=%.3f ms  teselas=%.1f  fps=%s" % (con_tot, tiles, b[2]))
    print("deltas emparejados ms: %s" % [round(d, 3) for d in deltas])
    print("delta medio=%.3f ms mediana=%.3f ms" % (statistics.mean(deltas),
                                                    statistics.median(deltas)))
    print("coste MERMA=%.9f ms/chunk (%.2f ns)  vanilla=%.9f ms/seccion (%.1f ns)" % (
        merma_chunk, merma_chunk * 1e6, vanilla_sec, vanilla_sec * 1e6))
    print("ratio=%.2f %%  (meta <= 50 %%: %s)" % (ratio, "PASA" if ratio <= 50.0 else "NO"))
    return 0


if __name__ == "__main__":
    sys.exit(main())
