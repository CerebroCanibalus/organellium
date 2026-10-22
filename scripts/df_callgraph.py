#!/usr/bin/env python3
"""[DELTA] Estudio del COSTE del programa DF->OpenCL: grafo de llamadas POR PUNTO.

POR QUE EXISTE (2026-10-22, estudio del General "estudiemos bien"): el primer lattice del
esqueleto del coral cuesta ~3 s para 14.161 puntos (0,21 ms/punto) mientras el arbol de 23
hojas cuesta 2 ms (0,00014 ms/punto). El tamano del programa NO lo explica (bajarlo un 43%
no movio el tiempo). Lo que hay que ver es CUANTAS VECES se ejecuta cada cosa por punto.

QUE HACE: parsea el .cl (definiciones + cuerpos), cuenta las llamadas de cada funcion y
propaga la multiplicidad desde el kernel (o desde la raiz que se le pida). Sin GPU, sin JVM.

USO:
  python scripts/df_callgraph.py build/_spline_src.cl
  python scripts/df_callgraph.py build/_spline_src.cl --entry df_eval --top 15
"""

import argparse
import collections
import re
import sys

DEF_RE = re.compile(r"\bstatic\s+(?:float|double)\s+(\w+)\s*\(")
CALL_RE = re.compile(r"\b([A-Za-z_]\w*)\s*\(")


def parse(src):
    """Devuelve {nombre: cuerpo} de cada funcion `static float|double NOMBRE(...)`."""
    cuerpos = {}
    i = 0
    while True:
        m = DEF_RE.search(src, i)
        if not m:
            break
        nombre = m.group(1)
        # localizar la llave de apertura del cuerpo (despues del cierre del parentesis)
        j = src.index("(", m.end() - 1)
        prof = 0
        while j < len(src):
            if src[j] == "(":
                prof += 1
            elif src[j] == ")":
                prof -= 1
                if prof == 0:
                    break
            j += 1
        k = src.index("{", j)
        prof = 0
        fin = k
        while fin < len(src):
            if src[fin] == "{":
                prof += 1
            elif src[fin] == "}":
                prof -= 1
                if prof == 0:
                    break
            fin += 1
        cuerpos[nombre] = src[k + 1:fin]
        i = fin + 1
    return cuerpos


def llamadas(cuerpo, conocidas):
    """Llamadas dentro de un cuerpo: {nombre: n}. Ignora las de la lista de exclusion."""
    fuera = collections.Counter()
    for m in CALL_RE.finditer(cuerpo):
        n = m.group(1)
        if n in conocidas or n in ("leaf_eval", "blended_eval", "normal_core",
                                   "mth_lerp", "col_read", "coord_eval", "spline_eval"):
            if n in ("if", "while", "for", "switch", "return"):
                continue
            fuera[n] += 1
    return fuera


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("cl")
    ap.add_argument("--entry", default="df_eval", help="kernel o funcion raiz")
    ap.add_argument("--top", type=int, default=15)
    args = ap.parse_args()

    src = open(args.cl, encoding="utf-8", errors="replace").read()
    cuerpos = parse(src)
    conocidas = set(cuerpos)

    # el kernel: su "cuerpo" es lo que hay entre su llave de apertura y la de cierre
    entry = args.entry
    if entry not in cuerpos:
        m = re.search(r"__kernel\s+void\s+" + re.escape(entry) + r"\s*\(", src)
        if not m:
            print("no encuentro la entrada", entry)
            return 1
        j = src.index("{", m.end())
        prof = 0
        fin = j
        while fin < len(src):
            if src[fin] == "{":
                prof += 1
            elif src[fin] == "}":
                prof -= 1
                if prof == 0:
                    break
            fin += 1
        cuerpos[entry] = src[j + 1:fin]

    grafo = {n: llamadas(c, conocidas) for n, c in cuerpos.items()}

    # Multiplicidad por punto = numero de CAMINOS desde la entrada (cada camino es una
    # ejecucion: los cuerpos generados no tienen bucles alrededor de las llamadas; los `while`
    # son busquedas binarias). OJO: hay que propagar el INCREMENTO, no el total (propagar el
    # total re-multiplica las aristas de un nodo por cada camino que lo alcanza => numeros
    # astronomicos falsos: medido, 1e21).
    mult = collections.Counter({entry: 1})
    cola = [(entry, 1)]
    aristas = collections.Counter()
    while cola:
        n, w = cola.pop()
        for hijo, k in grafo.get(n, {}).items():
            inc = w * k
            aristas[(n, hijo)] += inc
            if hijo in conocidas:
                mult[hijo] += inc
                cola.append((hijo, inc))

    total_stmt = 0
    for n, c in cuerpos.items():
        stmts = c.count(";")
        total_stmt += mult[n] * stmts

    print("programa: %s  (%d chars, %d funciones)" % (args.cl, len(src), len(conocidas)))
    print("entrada : %s" % entry)
    print("")
    print("LLAMADAS POR PUNTO (multiplicidad instantanea):")
    for n in ("leaf_eval", "blended_eval", "normal_core", "coord_eval", "spline_eval"):
        print("  %-14s %8d" % (n, sum(v for (_, h), v in aristas.items() if h == n)))
    print("")
    print("PESO: %.0f sentencias ejecutadas por punto (suma mult x stmts)" % total_stmt)
    print("")
    print("TOP %d FUNCIONES POR INVOCACIONES POR PUNTO:" % args.top)
    for n, k in mult.most_common(args.top):
        if n == entry:
            continue
        stmts = cuerpos[n].count(";")
        print("  %-12s x%-7d  %4d stmts  -> %10.0f stmts/punto" % (n, k, stmts, k * stmts))
    print("")
    print("HOJAS MAS CARAS (llamadas a leaf_eval/blended_eval):")
    caras = sorted(((v, a, b) for (a, b), v in aristas.items()
                    if b in ("leaf_eval", "blended_eval")), reverse=True)
    for v, a, b in caras[:10]:
        print("  %-12s -> %-13s x%d" % (a, b, v))
    return 0


if __name__ == "__main__":
    sys.exit(main())
