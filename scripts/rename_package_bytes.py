#!/usr/bin/env python3
"""
rename_package_bytes.py - Reemplazo de paquete a NIVEL DE BYTES.

SEGURO POR CONSTRUCCION: no decodifica ni re-encodea nada. Lee bytes, reemplaza
secuencias ASCII y escribe bytes. No puede corromper UTF-8, BOM ni line endings.

POR QUE EXISTE (landmine medido 2026-10-15): reescribir archivos con
ReadAllText/WriteAllText de PowerShell pasando una encoding explicita CORROMPE EN
SILENCIO los archivos con BOM UTF-8 (AGENTS.md: EF BB BF). ReadAllText(path, enc)
DETECTA el BOM: decodifica UTF-8 (caracteres reales: circulo tachado, em-dash) y
despues ESCRIBE con la encoding dada; los caracteres fuera de ella caen al
best-fit del encoder (circulo tachado -> '?', em-dash -> '-') y TODO el archivo
queda reescrito. Un test con GetString/GetBytes NO lo ve (no pasa por el BOM).

Uso:
    python scripts/rename_package_bytes.py --pair old=new [--pair old2=new2 ...] <archivo|dir> ...
    python scripts/rename_package_bytes.py --pair a.b.c=x.y.z --dry-run src/
    python scripts/rename_package_bytes.py --pair old=new --list   # solo lista, no escribe

Extensiones que procesa: .java .kts .json .properties .toml .accesswidener .md
(dirs: se recorre recursivo; se saltan build/, .git/, .gradle/, run/, test-server/).
Reporta por archivo: reemplazos y bytes altos antes/despues (deben coincidir).
"""
import argparse
import os
import sys

EXTS = (".java", ".kts", ".json", ".properties", ".toml", ".accesswidener", ".md", ".py", ".cfg")
# Archivos SIN extension que SI son referencias reales (landmine 2026-10-15):
#   META-INF/services/<fqn-de-la-interfaz>  -> contenido: FQN del provider (ServiceLoader).
# Un FQN viejo ahi NO lo ve el build y revienta en runtime con ServiceConfigurationError.
EXTRA_BASENAMES = ("services",)
SKIP_DIRS = ("build", ".git", ".gradle", "run", "test-server", ".settings", "idea")

# Lineas que NO se reescriben NUNCA: referencian la estructura del UPSTREAM, no la nuestra.
# Corromperlas mata el diff contra el upstream y gen_modules lo flagea como ORIGINAL_MISSING.
# Formato del marcador: // [UPSTREAM via rebrand] (fecha) - Original: org/embeddedt/embeddium/impl/...
KEEP_LINE_MARKERS = (b"Original:", b"[UPSTREAM via rebrand]")


def high(b):
    return sum(1 for x in b if x > 127)


def replace_lines(data, pairs):
    """
    Reemplaza por lineas, saltando las lineas protegidas (KEEP_LINE_MARKERS).
    Preserva los terminadores tal cual (split/join por \\n, sin tocar \\r).
    """
    lines = data.split(b"\n")
    hits = 0
    for i, ln in enumerate(lines):
        if any(m in ln for m in KEEP_LINE_MARKERS):
            continue
        for old, new in pairs:
            hits += ln.count(old)
            ln = ln.replace(old, new)
        lines[i] = ln
    return b"\n".join(lines), hits


def process(path, pairs, dry):
    with open(path, "rb") as fh:
        data = fh.read()
    orig = data
    data, hits = replace_lines(data, pairs)
    if data == orig:
        return None
    if not dry:
        with open(path, "wb") as fh:
            fh.write(data)
    return (hits, high(orig), high(data))


def iter_files(targets):
    for t in targets:
        if os.path.isfile(t):
            if t.endswith(EXTS) or os.path.basename(os.path.dirname(t)) in EXTRA_BASENAMES:
                yield t
        elif os.path.isdir(t):
            for root, dirs, files in os.walk(t):
                dirs[:] = [d for d in dirs if d not in SKIP_DIRS]
                in_services = os.path.basename(root) in EXTRA_BASENAMES
                for fn in files:
                    if fn.endswith(EXTS) or in_services:
                        yield os.path.join(root, fn)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--pair", action="append", required=True, help="old=new (repetible; se aplican EN ORDEN)")
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--list", action="store_true", help="lista archivos afectados, no escribe")
    ap.add_argument("targets", nargs="+")
    args = ap.parse_args()

    pairs = []
    for p in args.pair:
        if "=" not in p:
            print("ERROR: --pair necesita formato old=new: %s" % p)
            return 2
        old, new = p.split("=", 1)
        pairs.append((old.encode("utf-8"), new.encode("utf-8")))

    changed, total_hits, lost = 0, 0, []
    for path in iter_files(args.targets):
        r = process(path, pairs, args.dry_run or args.list)
        if r is None:
            continue
        hits, hb, ha = r
        changed += 1
        total_hits += hits
        if args.list:
            print("  %s  (%d reemplazos)" % (path, hits))
            continue
        flag = "OK" if hb == ha else "!!! BYTES PERDIDOS !!!"
        if hb != ha:
            lost.append(path)
        print("  %-88s hits=%3d  altos: %d -> %d  %s" % (path[-88:], hits, hb, ha, flag))

    verb = "afectaria" if (args.dry_run or args.list) else "modificado"
    print("  ---")
    print("  %s: %d archivo(s), %d reemplazos" % (verb, changed, total_hits))
    if lost:
        print("  !!! %d archivo(s) con BYTES ALTOS PERDIDOS -> revisar encoding !!!" % len(lost))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
