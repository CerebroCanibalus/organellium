#!/usr/bin/env python3
# -*- coding: ascii -*-
"""Convierte un archivo a ASCII puro (regla del proyecto: ASCII en .java/.py/.sh/.ps1).

Uso: python scripts/to_ascii.py <archivo> [...]
Trabaja a nivel de BYTES (no ReadAllText) para no corromper el archivo.
"""
import sys
from pathlib import Path

REPL = {
    "\\u00e1": "a", "\\u00e9": "e", "\\u00ed": "i", "\\u00f3": "o", "\\u00fa": "u",
    "\\u00fc": "u", "\\u00f1": "n", "\\u00e0": "a", "\\u00e8": "e", "\\u00ec": "i",
    "\\u00e2": "a", "\\u00f2": "o", "\\u00ea": "e", "\\u00ee": "i", "\\u00f4": "o",
    "\\u00fa": "u", "\\u00fb": "u", "\\u00bf": "?", "\\u00a1": "!",
    "\\u00c1": "A", "\\u00c9": "E", "\\u00cd": "I", "\\u00d3": "O", "\\u00da": "U",
    "\\u00d1": "N", "\\u00c0": "A", "\\u00c8": "E", "\\u00cc": "I", "\\u00d2": "O",
    "\\u00dc": "U",
    "\\u00ab": '"', "\\u00bb": '"', "\\u2014": "-", "\\u2013": "-", "\\u2026": "...",
    "\\u2192": "->", "\\u00b7": "-", "\\u2018": "'", "\\u2019": "'",
    "\\u201c": '"', "\\u201d": '"', "\\u00a0": " ", "\\u2264": "<=", "\\u2265": ">=",
    "\\u00d7": "x", "\\u221e": "inf",
}


def main():
    if len(sys.argv) < 2:
        print("uso: to_ascii.py <archivo> [...]")
        return 2
    for arg in sys.argv[1:]:
        p = Path(arg)
        data = p.read_bytes()
        text = data.decode("utf-8")
        out = []
        changed = 0
        for ch in text:
            if ord(ch) < 128:
                out.append(ch)
                continue
            rep = REPL.get("\\u%04x" % ord(ch))
            if rep is None:
                rep = "?"
                print(f"[WARN] {p}: caracter sin traduccion U+{ord(ch):04X} -> '?'")
            out.append(rep)
            changed += 1
        if changed:
            p.write_bytes("".join(out).encode("utf-8"))
        print(f"[OK] {p}: {changed} caracter(es) no-ascii")
    return 0


if __name__ == "__main__":
    sys.exit(main())
