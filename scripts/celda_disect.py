#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Diseccion por celda, FILA A FILA.

Por que existe: la primera version sumaba MEDIANAS de campos distintos. La suma de las
medianas NO es la mediana de la suma, y eso fabricaba un "AGUJERO" de 23-54 ms que no
existia. Aqui cada celda se procesa entera (su total menos la suma de SUS campos) y ese
deficit se promedia despues.

Uso: python scripts/celda_disect.py <run> [a,b]
"""
import re
import statistics as st
import sys
from pathlib import Path

BASE = Path("build/ab")
LINEA = re.compile(r"cuadro residente\(-?\d+,-?\d+\): ([^\r\n]*)")
KV = re.compile(r"(corona\+monda|[a-z_]+)=(-?\d+)")
CAMPOS = ["medula", "corona_monda", "rinon", "componer", "compilar", "tabla",
          "topes", "reglas", "resto", "empaquetar"]


def celdas_de(log):
    """Lista de dicts, uno por celda. `total` puede aparecer con otros campos o no."""
    out = []
    for m in LINEA.finditer(log.read_text(encoding="utf-8", errors="replace")):
        d = {k.replace("+", "_"): int(v) for k, v in KV.findall(m.group(1))}
        if "total" in d:
            out.append(d)
    return out


def cargar(root, arm):
    acum = []
    for f in sorted(root.glob(f"config_{arm}_r*.log")):
        acum.extend(celdas_de(f))
    return acum


def stats(vals):
    if not vals:
        return None
    return st.fmean(vals), st.median(vals), len(vals)


def main(run, brazos):
    root = BASE / run
    if not root.exists():
        cands = sorted(d for d in BASE.iterdir() if d.is_dir() and d.name.endswith(run))
        if not cands:
            print(f"no existe {run} en {BASE}")
            return 1
        root = cands[-1]

    datos = {a: cargar(root, a) for a in brazos}
    print(f"=== {root.name}  (ms por celda: media / mediana / n) ===\n")

    disponibles = [c for c in CAMPOS if any(c in f for a in brazos for f in datos[a])]
    print(f"{'campo':<14}" + "".join(f"{('brazo ' + a):>22}" for a in brazos))
    for c in disponibles + ["total"]:
        fila = f"{c:<14}"
        for a in brazos:
            s = stats([f[c] for f in datos[a] if c in f])
            fila += ("%22s" % "-") if not s else f"{s[0]:9.1f} /{s[1]:7.1f} /{s[2]:4d}"
        print(fila)

    print("\n--- deficit REAL por celda (total - suma de sus propios campos) ---")
    for a in brazos:
        defi = []
        for f in datos[a]:
            if all(c in f for c in disponibles):
                defi.append(f["total"] - sum(f[c] for c in disponibles))
        s = stats(defi)
        if s:
            veredicto = "OK" if abs(s[0]) <= 1.5 else "hay codigo sin nombre"
            print(f"  brazo {a}: deficit medio={s[0]:5.1f} ms  mediana={s[1]:5.1f}  "
                  f"n={s[2]}  -> {veredicto}")
        else:
            print(f"  brazo {a}: no se puede calcular (faltan campos: "
                  f"{set(disponibles) - set().union(*(set(f) for f in datos[a])) if datos[a] else '?'})")

    if len(brazos) == 2 and all(datos.get(a) for a in brazos):
        print("\n--- que campo explica la diferencia entre brazos ---")
        for c in disponibles + ["total"]:
            va = [f[c] for f in datos[brazos[0]] if c in f]
            vb = [f[c] for f in datos[brazos[1]] if c in f]
            if va and vb:
                ma, mb = st.fmean(va), st.fmean(vb)
                print(f"  {c:<14} {ma:7.1f} vs {mb:7.1f}  delta={ma - mb:+7.1f} ms/celda")
    return 0


if __name__ == "__main__":
    args = [a for a in sys.argv[1:]]
    br = ("a", "b")
    for i, a in enumerate(args):
        if a.startswith("brazos="):
            br = tuple(a.split("=")[1])
            args.pop(i)
            break
    sys.exit(main(args[0] if args else "", br))
