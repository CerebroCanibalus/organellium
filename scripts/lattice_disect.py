#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""DISECCION COMPLETA por celda, todas las sesiones del lattice.

La linea `[W-GPU coral] cuadro residente(...)` lleva 10 campos. En `lattice_real` el campo
`resto` NO existia (se anadia en 5aaf8daa), asi que `empaquetar` alli es el cajon de sastre.
Este script responde dos cosas separadas:
  1) que campo es ESTABLE entre sesiones (=> mecanismo real del lattice)
  2) que campo cambia de signo o de magnitud (=> el confusor que domina la tasa)
"""
import re
import statistics as st
from pathlib import Path

BASE = Path("build/ab")
RUNS = ["20261026T140519_lattice_real", "20261026T143259_lattice_v2"]
CAMPOS = ["medula", "corona_monda", "rinon", "componer", "tabla", "topes",
          "reglas", "resto", "empaquetar", "total"]
# `corona+monda` lleva un +, y en real faltan `resto`; nada de \w+ a pelo.
PAT = re.compile(r"cuadro residente\(-?\d+,-?\d+\): ([^\r\n]*)")

def campos(seg):
    out = {}
    for m in re.finditer(r"(corona\+monda|[\w]+)=(-?\d+)", seg):
        k = m.group(1).replace("+", "_")
        out[k] = int(m.group(2))
    return out

def de_rep(p):
    txt = p.read_text(encoding="utf-8", errors="replace")
    acc = {k: [] for k in CAMPOS}
    for m in PAT.finditer(txt):
        d = campos(m.group(1))
        for k in CAMPOS:
            if k in d:
                acc[k].append(d[k])
    return acc

datos = {}
for run in RUNS:
    for arm in ("a", "b"):
        todos = {k: [] for k in CAMPOS}
        for rep in (1, 2, 3):
            p = BASE / run / f"config_{arm}_r{rep}.log"
            if p.exists():
                for k, v in de_rep(p).items():
                    todos[k].extend(v)
        datos[(run, arm)] = todos

print("mediana de ms/por-celda, las 3 reps juntas (n= celdas medidas)\n")
cab = [k for k in CAMPOS if any(datos[r][k] for r in datos)]
for run in RUNS:
    print(f"--- {run[9:]} ---")
    print(f"{'brazo':<6}{'n':>7}" + "".join(f"{k:>15}" for k in cab))
    for arm in ("a", "b"):
        d = datos[(run, arm)]
        n = len(d["total"])
        fila = "".join(
            ("%15.1f" % st.median(d[k])) if d[k] else "%15s" % "-" for k in cab)
        print(f"{arm:<6}{n:>7}" + fila)
    for arm in ("a", "b"):
        d = datos[(run, arm)]
        suma = sum(st.median(d[k]) for k in cab if k != "total" and d[k])
        tot = st.median(d["total"]) if d["total"] else 0
        print(f"  brazo {arm}: suma de campos={suma:.1f}  total={tot:.1f}  "
              f"AGUJERO={tot - suma:.1f} ms")
    print()

print("=== ESTABILIDAD: mismo brazo en las dos sesiones (desplazamiento) ===")
for k in cab:
    if k == "resto":
        continue
    a1 = datos[(RUNS[0], "a")][k]; a2 = datos[(RUNS[1], "a")][k]
    b1 = datos[(RUNS[0], "b")][k]; b2 = datos[(RUNS[1], "b")][k]
    if not (a1 and a2 and b1 and b2):
        continue
    ma, mb, na, nb = st.median(a1), st.median(a2), st.median(b1), st.median(b2)
    da = ("%+.1f%%" % ((mb - ma) / ma * 100)) if ma else "n/d"
    db = ("%+.1f%%" % ((nb - na) / na * 100)) if na else "n/d"
    print(f"  {k:<14} A {ma:6.1f} -> {mb:6.1f} ({da:>8})   "
          f"B {na:6.1f} -> {nb:6.1f} ({db:>8})")

# EL COMPUTO DE GPU: los campos que SI dependen del lattice. `resto`, `empaquetar` y el
# AGUJERO no dependen del numero de puntos del lattice.
GPU = ["medula", "corona_monda", "rinon", "componer", "tabla", "topes", "reglas"]
print()
print("=== COMPUTO DE GPU por celda (suma de campos que dependen del lattice) ===")
tot = {}
for run in RUNS:
    for arm in ("a", "b"):
        d = datos[(run, arm)]
        s = sum(st.median(d[k]) for k in GPU if d[k])
        tot[(run, arm)] = s
        print(f"  {run[9:16]} brazo {arm}: {s:6.1f} ms/celda")
for run in RUNS:
    a, b = tot[(run, "a")], tot[(run, "b")]
    print(f"  {run[9:16]}: grueso vs vanilla = {(a - b) / b * 100:+.1f} %")

print()
print("=== EFECTO DEL LATTICE dentro de cada sesion (A menos B) ===")
for k in cab:
    fila = []
    for run in RUNS:
        d = datos[(run, "a")]; e = datos[(run, "b")]
        if d[k] and e[k] and st.median(e[k]):
            ma, mb = st.median(d[k]), st.median(e[k])
            fila.append(f"{run[9:16]} {ma:6.1f} vs {mb:6.1f} = {(ma-mb)/mb*100:+6.1f}%")
    if fila:
        print(f"  {k:<14} " + " | ".join(fila))
