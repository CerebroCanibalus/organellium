#!/usr/bin/env python3
"""
dead_code_report.py - Barrido de codigo muerto MEDIDO (no a ojo).

Tres chequeos, cada uno con su evidencia:

  A) MIXINS NO APLICABLES: el MixinPlugin escanea los paths de recursos
     mixin/{core,features,modcompat,workarounds}. Un @Mixin FUERA de ese arbol no lo
     escanea nadie => nunca se aplica. (Los registrados en el JSON cuentan como OK.)

  B) CLASES SIN REFERENCIAS: cuenta usos reales (import, uso en el mismo paquete, FQN,
     y menciones en recursos: json/toml/properties/services/accesswidener).
     EXCLUYE lo que se registra por anotacion o por framework (no se "usa" por nombre):
     @Mod, @EventBusSubscriber, @Mixin, package-info, y todo lo que vive en src/test
     o src/gametest.

  C) CARPETAS DE 1 ARCHIVO: candidatas a fusionar (el usuario pidio "menos carpetas").

Uso:
    python scripts/dead_code_report.py            # reporte completo
    python scripts/dead_code_report.py --json     # salida cruda
"""
import argparse
import json
import os
import re
from collections import defaultdict

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC_ROOTS = {
    "neoforge": os.path.join(ROOT, "organellium-neoforge", "src", "main", "java"),
    "api": os.path.join(ROOT, "organellium-api", "src", "main", "java"),
    "engine": os.path.join(ROOT, "organellium-engine", "src", "main", "java"),
    "cytoplasm": os.path.join(ROOT, "cytoplasm", "src", "main", "java"),
    "ferrumius": os.path.join(ROOT, "ferrumius", "src", "main", "java"),
}
RESOURCE_ROOTS = [
    os.path.join(ROOT, "organellium-neoforge", "src", "main", "resources"),
    os.path.join(ROOT, "organellium-neoforge", "src", "gametest", "resources"),
    os.path.join(ROOT, "organellium-api", "src", "main", "resources"),
]
# R3: el plugin escanea {render,worldgen,glue}/mixin/**. Un @Mixin FUERA de ahi no lo ve nadie.
MIXIN_SCANNED_PREFIXES = ("render/mixin/", "worldgen/mixin/", "glue/mixin/")
RE_PKG = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)
RE_CLASS = re.compile(r"\b(?:public|final|abstract|\s)*\s*(?:class|interface|enum|record)\s+(\w+)")
ANNOT_KEEP = ("@Mod", "@EventBusSubscriber", "@Mixin")


def iter_java(root):
    if not os.path.isdir(root):
        return
    for r, dirs, files in os.walk(root):
        dirs[:] = [d for d in dirs if d not in ("build",)]
        for fn in files:
            if fn.endswith(".java"):
                yield os.path.join(r, fn)


def read(p):
    with open(p, "r", encoding="utf-8", errors="replace") as fh:
        return fh.read()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    classes = []      # (module, path, pkg, name, fqn, text)
    for mod, root in SRC_ROOTS.items():
        for p in iter_java(root):
            t = read(p)
            m = RE_PKG.search(t)
            if not m:
                continue
            pkg = m.group(1)
            cm = RE_CLASS.search(t)
            if not cm:
                continue
            name = cm.group(1)
            classes.append({
                "module": mod, "path": p, "rel": os.path.relpath(p, ROOT).replace("\\", "/"),
                "pkg": pkg, "name": name, "fqn": "%s.%s" % (pkg, name), "text": t,
            })

    # recursos como texto plano (una sola pasada)
    resource_text = ""
    for rr in RESOURCE_ROOTS:
        if not os.path.isdir(rr):
            continue
        for r, dirs, files in os.walk(rr):
            for fn in files:
                try:
                    resource_text += read(os.path.join(r, fn)) + "\n"
                except OSError:
                    pass

    # A) mixins que NADIE registra.
    # Dos casos: (1) @Mixin dentro de nuestro arbol pero fuera de los subpaquetes que el
    # MixinPlugin escanea; (2) @Mixin FUERA del arbol y que no figura en ningun mixins.json.
    # El vendor (net/vulkanmod) se excluye: lo registra SU plugin y SU config.
    OUR_MIXIN_DIR = "team/visceral/organellium/mixin/"
    mixin_bad = []
    for c in classes:
        if "@Mixin" not in c["text"]:
            continue
        if c["rel"].startswith("organellium-neoforge/src/main/java/net/vulkanmod/"):
            continue
        # registrado explicitamente en un mixins.json?
        simple = c["name"]
        if re.search(r'"[\w.]*%s"' % re.escape(simple), resource_text):
            continue
        # R3: el plugin escanea {render,worldgen,glue}/mixin/** (relativo a organellium/)
        rel_org = c["rel"].split("team/visceral/organellium/", 1)[-1]
        if any(rel_org.startswith(p) for p in MIXIN_SCANNED_PREFIXES):
            continue  # lo escanea el plugin
        mixin_bad.append(c)

    # B) clases sin referencias
    by_pkg = defaultdict(list)
    for c in classes:
        by_pkg[c["pkg"]].append(c)

    orphans = []
    for c in classes:
        if any(a in c["text"] for a in ANNOT_KEEP):
            continue
        if c["name"] == "package-info":
            continue
        if c["rel"].startswith("organellium-neoforge/src/main/java/net/vulkanmod/"):
            continue  # vendor: su registro es dinamico (pipelines por nombre), fuera de alcance
        fqn = c["fqn"]
        refs = 0
        for o in classes:
            if o["path"] == c["path"]:
                continue
            t = o["text"]
            if fqn in t:
                refs += 1
            elif o["pkg"] == c["pkg"] and re.search(r"\b%s\b" % re.escape(c["name"]), t):
                refs += 1
        if refs == 0 and (fqn in resource_text or c["name"] in resource_text):
            refs = 1  # referenciada en recursos
        if refs == 0:
            orphans.append(c)

    # C) carpetas con 1 archivo
    dir_count = defaultdict(int)
    for c in classes:
        dir_count[os.path.dirname(c["rel"])] += 1
    singles = sorted([d for d, n in dir_count.items() if n == 1])

    if args.json:
        print(json.dumps({
            "mixin_bad": [c["rel"] for c in mixin_bad],
            "orphans": [{"rel": c["rel"], "fqn": c["fqn"], "module": c["module"]} for c in orphans],
            "single_dirs": singles,
        }, indent=2))
        return 0

    print("=== A) MIXINS QUE NADIE ESCANEA (fuera de %s) ===" % (MIXIN_SCANNED_PREFIXES,))
    if not mixin_bad:
        print("  ninguno")
    for c in mixin_bad:
        print("  %s" % c["rel"])
    print()
    print("=== B) CLASES SIN REFERENCIAS (%d) ===" % len(orphans))
    for c in sorted(orphans, key=lambda x: x["rel"]):
        print("  [%s] %s" % (c["module"], c["rel"]))
    print()
    print("=== C) CARPETAS CON 1 SOLO ARCHIVO (%d) ===" % len(singles))
    for d in singles:
        print("  %s" % d)
    print()
    print("TOTAL: %d mixins huerfanos, %d clases sin referencias, %d carpetas de 1 archivo" % (
        len(mixin_bad), len(orphans), len(singles)))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
