#!/usr/bin/env python3
"""
folder_merge_plan.py - Plan de fusion de carpetas de 1 archivo con su padre.

POR QUE EXISTE: fusionar carpetas de 1 archivo reduce anidamiento, pero NO siempre es
seguro. Este script aplica las reglas medidas en Batch 3 (2026-10-15):

  1. HOJA vs CONTENEDOR: una carpeta con subcarpetas es una RAIZ DE NAMESPACE (ej.
     render/gl tiene 11 subcarpetas: GlObject vive ahi por diseno). Solo se fusionan HOJAS.
     Ademas, fusionar un contenedor crea CADENAS (unix -> platform -> common) que exigen
     orden de ejecucion. Con hojas solas no hay cadenas.
  2. MIXIN: la ruta es SEMANTICA (ver scripts/mixin_gating_check.py). Un merge es seguro
     SOLO si el destino preserva los matches de isRenderOnlyMixin e isGlPathMixin.
  3. CONFIG EXPLICITA: ferrumius/ribosome listan clases por nombre en su mixins.json ->
     mover rompe la entrada.
  4. COLISION: si el padre ya tiene un archivo con el mismo nombre, no se puede.
  5. LAYOUT OBJETIVO: el plan de reorg (docs/plans/reorganizacion-modulos.md) nombra
     ciertas carpetas como objetivo (common/math, common/integrity) -> NO fusionar.

USO:
    python scripts/folder_merge_plan.py            # lista fusionables + excluidas
    python scripts/folder_merge_plan.py --json out.json   # volcar el plan
"""
import argparse
import json
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA = os.path.join(ROOT, "organellium-neoforge", "src", "main", "java")
ORG = os.path.join(JAVA, "team", "visceral", "organellium")
# R3: un config por dominio, y su paquete ES su raiz. El plugin escanea {render,worldgen,glue}/mixin/**.
DOMAIN_MIXIN_ROOTS = {d: os.path.join(ORG, d, "mixin") for d in ("render", "worldgen", "glue")}
# camino GL (relativo al paquete del config render): un merge que lo cambie habilita el mixin bajo vulkan
GL_PATH = ("render/", "gui/", "model/", "postprocess/", "options/", "post/", "shader/",
           "textures/", "workarounds/context_creation/", "workarounds/event_loop/")

RENDER_ONLY = ["core/render/", "features/render/", "core/gui/", "features/gui/"]
VULKAN_OFF = ["core/render/", "core/gui/", "core/model/", "core/postprocess/",
              "features/render/", "features/gui/", "features/model/", "features/options/",
              "features/post/", "features/shader/", "features/textures/",
              "workarounds/context_creation/", "workarounds/event_loop/"]

# configs con lista EXPLICITA de clases + package
EXPLICIT_CONFIGS = {"ferrumius/mixin", "ribosome/mixin"}
# carpetas nombradas en el layout objetivo del plan de reorg
PLAN_KEEP = {"common/math", "common/integrity"}


def matches(rel, prefixes):
    return tuple(p for p in prefixes if rel.startswith(p))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--json")
    args = ap.parse_args()

    safe, unsafe = [], []
    for dirpath, _dirs, filenames in os.walk(ORG):
        java = [f for f in filenames if f.endswith(".java")]
        if len(java) != 1:
            continue
        parent = os.path.dirname(dirpath)
        if parent == ORG or parent == JAVA:
            continue
        rel = os.path.relpath(dirpath, JAVA).replace("\\", "/")
        prel = os.path.relpath(dirpath, ORG).replace("\\", "/")
        fname = java[0]

        if os.path.exists(os.path.join(parent, fname)):
            unsafe.append((rel, "colision de nombre con el padre"))
            continue
        if prel in EXPLICIT_CONFIGS:
            unsafe.append((rel, "config explicito de mixins (package + lista de clases)"))
            continue
        if prel in PLAN_KEEP:
            unsafe.append((rel, "nombrada en el layout objetivo del plan de reorg"))
            continue
        subs = [d for d in os.listdir(dirpath) if os.path.isdir(os.path.join(dirpath, d))]
        if subs:
            unsafe.append((rel, "contenedor (subcarpetas: %s) - raiz de namespace" % ",".join(sorted(subs))))
            continue
        for dom, mroot in DOMAIN_MIXIN_ROOTS.items():
            if not os.path.normpath(dirpath).startswith(os.path.normpath(mroot) + os.sep):
                continue
            relm = os.path.relpath(dirpath, mroot).replace("\\", "/")
            prelm = os.path.relpath(parent, mroot).replace("\\", "/")
            if prelm == ".":
                unsafe.append((rel, "mixin en la RAIZ del config: sin puntos no hay regla que lo cubra"))
            elif dom == "render" and (matches(relm + "/", GL_PATH) != matches(prelm + "/", GL_PATH)):
                unsafe.append((rel, "mixin: el merge cambiaria el gating del camino GL"))
            break
        if unsafe and unsafe[-1][0] == rel:
            continue
        old_pkg = prel.replace("/", ".")
        new_pkg = "/".join(prel.split("/")[:-1]).replace("/", ".")
        safe.append({"dir": rel, "file": fname, "old_pkg": old_pkg, "new_pkg": new_pkg})

    print("=== FUSIONABLES (hojas, sin cambio de comportamiento): %d ===" % len(safe))
    for s in sorted(safe, key=lambda x: x["dir"]):
        print("  %-72s <- %s" % (s["dir"].replace("team/visceral/organellium/", ""), s["file"]))
    print()
    print("=== EXCLUIDAS: %d ===" % len(unsafe))
    for rel, why in sorted(unsafe):
        print("  %-72s %s" % (rel.replace("team/visceral/organellium/", ""), why))

    if args.json:
        with open(args.json, "w", encoding="utf-8") as fh:
            json.dump(safe, fh, indent=1)
        print("\n  plan escrito: %s (%d movimientos)" % (args.json, len(safe)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
