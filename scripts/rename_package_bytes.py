#!/usr/bin/env python3
# Reemplazo de paquete a NIVEL DE BYTES (seguro por construccion: no decodifica nada).
# Uso: python scripts/_apply_rename.py <archivo> [<archivo> ...]
import sys
import os

PAIRS = [
    (b"team.visceral.organellium.impl.server", b"team.visceral.organellium.worldgen"),
    (b"team/visceral/organellium/impl/server", b"team/visceral/organellium.worldgen"),
    (b"impl.server", b"worldgen"),
    (b"impl/server", b"worldgen"),
]


def apply(path):
    with open(path, "rb") as fh:
        data = fh.read()
    orig = data
    hits = 0
    for old, new in PAIRS:
        hits += data.count(old)
        data = data.replace(old, new)
    if data != orig:
        with open(path, "wb") as fh:
            fh.write(data)
        return hits
    return 0


def high(b):
    return sum(1 for x in b if x > 127)


total = 0
for p in sys.argv[1:]:
    if not os.path.exists(p):
        print("  FALTA: %s" % p)
        continue
    with open(p, "rb") as fh:
        before = fh.read()
    h = apply(p)
    with open(p, "rb") as fh:
        after = fh.read()
    print("  %-55s reemplazos=%3d  bytes altos: %d -> %d  %s" % (
        os.path.basename(p), h, high(before), high(after),
        "OK" if high(before) == high(after) else "!!! BYTES PERDIDOS !!!"))
    total += h
print("  total reemplazos: %d" % total)
