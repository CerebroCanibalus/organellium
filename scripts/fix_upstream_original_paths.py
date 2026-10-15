#!/usr/bin/env python3
# Reparacion one-off (v2): restaura las rutas del upstream en las lineas "Original:".
# Prueba varias REVERSIONES candidatas y acepta la primera cuyo archivo EXISTA en el upstream.
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
UPSTREAMS = {
    "embeddium": r"<embeddium-upstream>-upstream\src\main\java",
    "volcanic": r"<neoforge-workspace>\volcanic-upstream\src\main\java",
}
RE_ORIG = re.compile(rb"Original:\s*(\S+)")
SRC = [os.path.join(ROOT, m, "src") for m in
       ("organellium-neoforge", "organellium-api", "organellium-engine", "cytoplasm", "ferrumius")]

# Reversiones candidatas: de la forma RENOMBRADA a la forma ORIGINAL del upstream.
# El orden importa: los pares mas especificos primero.
REVERSIONS = [
    ("render/gl/", "impl/gl/"),
    ("render/model/", "impl/model/"),
    ("render/world/", "impl/world/"),
    ("render/gui/", "impl/gui/"),
    ("render/", "impl/render/"),
    ("worldgen/engine/", "impl/worldgen/"),
    ("worldgen/cauce/", "impl/cauce/"),
    ("worldgen/light/", "impl/light/"),
    ("worldgen/", "impl/server/"),
    ("/worldgen/", "/impl/worldgen/"),
    ("renderer/", "impl/renderer/"),
]


def exists_upstream(rel):
    for base in UPSTREAMS.values():
        if os.path.isfile(os.path.join(base, rel.replace("/", os.sep))):
            return True
    return False


def candidates(rel):
    out = []
    for new, old in REVERSIONS:
        if new in rel:
            out.append(rel.replace(new, old))
    # reinsertar impl/ antes de un segmento conocido (caso generico)
    parts = rel.split("/")
    for i, seg in enumerate(parts):
        if seg in ("render", "model", "gui", "gl", "world", "compat", "config", "mixin", "events", "interfaces", "api") and i >= 1:
            out.append("/".join(parts[:i] + ["impl"] + parts[i:]))
            break
    return out


fixed, unresolved, ok, total = 0, [], 0, 0
for base in SRC:
    if not os.path.isdir(base):
        continue
    for root, dirs, files in os.walk(base):
        dirs[:] = [d for d in dirs if d not in ("build",)]
        for fn in files:
            if not fn.endswith(".java"):
                continue
            p = os.path.join(root, fn)
            with open(p, "rb") as fh:
                data = fh.read()
            m = RE_ORIG.search(data)
            if not m:
                continue
            total += 1
            rel = m.group(1).decode()
            if exists_upstream(rel):
                ok += 1
                continue
            new_rel = next((c for c in candidates(rel) if exists_upstream(c)), None)
            if new_rel:
                with open(p, "wb") as fh:
                    fh.write(data.replace(m.group(1), new_rel.encode()))
                fixed += 1
            else:
                unresolved.append((os.path.relpath(p, ROOT), rel))

print("  marcadores con Original: %d  (ya correctos: %d)" % (total, ok))
print("  reparados en esta pasada: %d" % fixed)
print("  SIN RESOLVER: %d" % len(unresolved))
for f, r in unresolved[:20]:
    print("    %-60s %s" % (f[-60:], r))
sys.exit(1 if unresolved else 0)
