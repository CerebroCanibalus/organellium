#!/usr/bin/env python3
"""
mixin_rules_sync.py - Sincroniza MixinConfig con la estructura real de carpetas.

POR QUE: MixinConfig.addMixinRule("<pkg>", true) es la tabla que el MixinPlugin usa en
isMixinEnabled(). Un paquete SIN regla que lo cubra => el mixin se DESACTIVA con
ERROR "No rules matched mixin". Y una regla para un paquete que YA NO EXISTE es ruido que
miente sobre la estructura (regla 13: no documentar lo que no existe).

Este script borra SOLO las reglas cuya carpeta bajo mixin/ no existe. Si la carpeta existe
(aunque hoy no tenga mixin) la regla se conserva: cubriria mixins futuros ahi.

SEGURIDAD: antes de escribir, verifica que TODO mixin @Mixin sigue cubierto por alguna regla
ancestro. Si alguno quedaria sin cobertura, NO escribe y sale con error.

USO:
    python scripts/mixin_rules_sync.py --dry-run
    python scripts/mixin_rules_sync.py
"""
import argparse
import os
import re
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MIXIN = os.path.join(ROOT, "organellium-neoforge", "src", "main", "java",
                     "team", "visceral", "organellium", "mixin")
CFG = os.path.join(MIXIN, "MixinConfig.java")
ROOTS = ("core", "features", "modcompat", "workarounds")
RULE_RE = re.compile(r'this\.addMixinRule\("([^"]+)",\s*true\);')


def mixin_names():
    out = []
    for root in ROOTS:
        d = os.path.join(MIXIN, root)
        if not os.path.isdir(d):
            continue
        for dirpath, _dirs, files in os.walk(d):
            for fn in files:
                if fn.endswith(".java") and b"@Mixin(" in open(os.path.join(dirpath, fn), "rb").read():
                    out.append(os.path.relpath(os.path.join(dirpath, fn), MIXIN)
                               .replace("\\", "/")[:-5].replace("/", "."))
    return out


def covered(name, rules):
    parts = name.split(".")
    return any(".".join(parts[:i]) in rules for i in range(1, len(parts)))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    with open(CFG, "rb") as fh:
        data = fh.read()
    text = data.decode("utf-8", "surrogateescape")
    rules = RULE_RE.findall(text)

    orphan = [r for r in rules if not os.path.isdir(os.path.join(MIXIN, r.replace(".", os.sep)))]
    print("=== reglas: %d   huerfanas (carpeta inexistente): %d ===" % (len(rules), len(orphan)))
    for o in orphan:
        print("    - " + o)

    kept = [r for r in rules if r not in orphan]
    names = mixin_names()
    uncovered = [n for n in names if not covered(n, set(kept))]
    if uncovered:
        print("\n  !! %d mixin(s) quedarian SIN regla -> NO se escribe:" % len(uncovered))
        for u in uncovered[:10]:
            print("       " + u)
        return 1

    print("\n  cobertura verificada: los %d mixins siguen cubiertos" % len(names))
    if not orphan:
        print("  nada que hacer.")
        return 0
    if args.dry_run:
        print("  (dry-run: no se escribio)")
        return 0

    out = []
    removed = 0
    for ln in text.split("\n"):
        m = RULE_RE.search(ln)
        if m and m.group(1) in orphan:
            removed += 1
            continue
        out.append(ln)
    with open(CFG, "wb") as fh:
        fh.write("\n".join(out).encode("utf-8", "surrogateescape"))
    print("  reglas removidas: %d   restantes: %d" % (removed, len(kept)))
    return 0


if __name__ == "__main__":
    sys.exit(main())
