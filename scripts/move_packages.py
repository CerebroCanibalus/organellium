#!/usr/bin/env python3
# Driver de mudanza de paquetes (one-off): git mv + reemplazo por bytes.
#
# Clave: los pares se ORDENAN por longitud del patron DESCENDENTE. Asi `impl.compatibility`
# se reemplaza antes que `impl.compat` (que es su prefijo) y no se comen entre si.
#
# Uso: python scripts/_do_move.py <mapping.txt>
#   mapping.txt: una linea por movimiento, "origen/dir=destino/dir" (paths relativos a
#   organellium-neoforge/src/main/java/team/visceral/organellium/).
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
JAVA_ROOT = os.path.join(ROOT, "organellium-neoforge", "src", "main", "java")
PKG_ROOT = "team/visceral/organellium"
BASE = os.path.join(JAVA_ROOT, "team", "visceral", "organellium")

sys.path.insert(0, os.path.join(ROOT, "scripts"))
from rename_package_bytes import iter_files, process, high  # noqa: E402


def main():
    mapping_file = sys.argv[1]
    moves = []
    for ln in open(mapping_file, "r", encoding="utf-8"):
        ln = ln.strip()
        if not ln or ln.startswith("#"):
            continue
        src, dst = ln.split("=", 1)
        moves.append((src.strip(), dst.strip()))

    # 1) git mv
    print("=== git mv ===")
    for src, dst in moves:
        s = os.path.join(BASE, src.replace("/", os.sep))
        d = os.path.join(BASE, dst.replace("/", os.sep))
        if not os.path.exists(s):
            print("  FALTA origen: %s" % src)
            continue
        os.makedirs(os.path.dirname(d), exist_ok=True)
        r = subprocess.run(["git", "mv", s, d], cwd=ROOT, capture_output=True, text=True)
        n = sum(1 for _r, _d, f in os.walk(d) for x in f if x.endswith(".java"))
        print("  %-28s -> %-28s %s" % (src, dst, "OK (%d)" % n if r.returncode == 0 else "ERR " + r.stderr.strip()))

    # 2) pares, ordenados por longitud descendente
    pairs = []
    for src, dst in moves:
        # para archivos sueltos (impl/Organellium.java) el paquete es el nombre sin .java
        s_name, d_name = src, dst
        if src.endswith(".java"):
            s_name = src[:-5]
            d_name = dst[:-5]
        sp, dp = s_name.replace("/", "."), d_name.replace("/", ".")
        pairs += [
            ("%s.%s" % (PKG_ROOT.replace("/", "."), sp), "%s.%s" % (PKG_ROOT.replace("/", "."), dp)),
            ("%s/%s" % (PKG_ROOT, src), "%s/%s" % (PKG_ROOT, dst)),
            (sp, dp),
            (src, dst),
        ]
    pairs = sorted(set(pairs), key=lambda p: -len(p[0]))
    bpairs = [(a.encode(), b.encode()) for a, b in pairs]

    print("=== reemplazo (pares ordenados por longitud desc) ===")
    print("  %d pares unicos" % len(bpairs))
    changed, hits, lost = 0, 0, []
    for path in iter_files([ROOT]):
        r = process(path, bpairs, dry=False)
        if r is None:
            continue
        h, hb, ha = r
        changed += 1
        hits += h
        if hb != ha:
            lost.append(path)
    print("  %d archivos, %d reemplazos" % (changed, hits))
    if lost:
        print("  !!! %d con BYTES ALTOS PERDIDOS" % len(lost))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
