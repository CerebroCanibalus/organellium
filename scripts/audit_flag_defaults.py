#!/usr/bin/env python3
# -*- coding: ascii -*-
"""
AUDITORIA DE DEFAULTS DE FLAGS (2026-10-20).

POR QUE EXISTE:
    Un flag se lee en el CODIGO (`Boolean.getBoolean("organellium.X")` => ausente = FALSE)
    y el Gradle lo REENVIA con su propio default
    (`systemProperty("organellium.X", providers.systemProperty(...).getOrElse("true"))`).

    En el entorno de DESARROLLO (gradlew runClient) la property la inyecta el Gradle =>
    gana el default del GRADLE. En el JAR INSTALADO (el juego de verdad) NO hay Gradle =>
    la property no existe => gana el default del CODIGO.

    Si los dos defaults DIFIEREN, el juego que juega el General NO es el que midimos en dev.
    Es la misma familia del "BUG SISTEMICO DE FLAGS" del AGENTS (default opuesto entre el gate
    y el codigo), pero al reves: aqui el default del codigo es el que manda fuera de dev.

QUE HACE:
    1. Parsea `organellium-neoforge/build.gradle.kts`: para cada `systemProperty("flag", ...)`
       saca el default declarado (true / false / <orNull = sin default>).
    2. Parsea los `.java`: busca como se LEE cada flag y deduce su default efectivo:
         Boolean.getBoolean("f")                      -> ausente = FALSE
         parseBoolean(getProperty("f", "true"))       -> ausente = TRUE
         parseBoolean(getProperty("f", "false"))      -> ausente = FALSE
         getProperty("f") sin default                 -> ausente = NULL (tratar como false)
         getProperty("f", "<otro>")                   -> ausente = <otro>
    3. Compara y REPORTA las divergencias (codigo != gradle).

SALIDA: tabla por stdout + codigo de salida 1 si hay divergencias (para usarlo de GATE).

USO:  python scripts\audit_flag_defaults.py
      python scripts\audit_flag_defaults.py --json
"""

import argparse
import json
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parent.parent
GRADLE_KTS = REPO_ROOT / "organellium-neoforge" / "build.gradle.kts"
JAVA_ROOT = REPO_ROOT / "organellium-neoforge" / "src" / "main" / "java"

# systemProperty("flag", ...)  -> el flag y el resto de la linea (los calls del build
# son de una linea; el default se busca dentro de esa linea).
RE_SYSPROP = re.compile(r'systemProperty\(\s*"(?P<flag>organellium\.[A-Za-z0-9_.]+)"\s*,(?P<rest>.*)$')

# Lecturas en Java.
RE_BOOL_GET = re.compile(r'Boolean\.getBoolean\(\s*"(?P<flag>organellium\.[A-Za-z0-9_.]+)"\s*\)')
RE_PARSE_PROP = re.compile(
    r'Boolean\.parseBoolean\(\s*System\.getProperty\(\s*"(?P<flag>organellium\.[A-Za-z0-9_.]+)"'
    r'(?:\s*,\s*"(?P<dflt>[^"]*)")?\s*\)\s*\)'
)
RE_PROP = re.compile(
    r'System\.getProperty\(\s*"(?P<flag>organellium\.[A-Za-z0-9_.]+)"'
    r'(?:\s*,\s*"(?P<dflt>[^"]*)")?\s*\)'
)
RE_INT_PROP = re.compile(
    r'(?:Integer|getInteger)\.getInteger\(\s*"(?P<flag>organellium\.[A-Za-z0-9_.]+)"'
    r'(?:\s*,\s*(?P<dflt>[^)]*))?\s*\)'
)
RE_FLOAT_PROP = re.compile(
    r'(?:Float|Double)\.parse(?:Float|Double)\(\s*System\.getProperty\(\s*"(?P<flag>organellium\.[A-Za-z0-9_.]+)"'
    r'(?:\s*,\s*"(?P<dflt>[^"]*)")?\s*\)\s*\)'
)


def norm(value):
    """Normaliza un default a 'true' / 'false' / 'null' (sin default)."""
    if value is None:
        return "null"
    v = value.strip().strip('"').strip("'").lower()
    if v in ("true", "false"):
        return v
    if v == "":
        return "null"
    return value.strip()


def parse_gradle():
    """flag -> default declarado en el Gradle ('true'/'false'/'null' = sin default)."""
    text = GRADLE_KTS.read_text(encoding="utf-8", errors="replace")
    out = {}
    for line in text.splitlines():
        for m in RE_SYSPROP.finditer(line):
            flag = m.group("flag")
            rest = " ".join(m.group("rest").split())
            if 'getOrElse("true")' in rest:
                dflt = "true"
            elif 'getOrElse("false")' in rest:
                dflt = "false"
            elif "getOrElse(" in rest:
                mm = re.search(r'getOrElse\(\s*"?([^")]+)"?\s*\)', rest)
                dflt = norm(mm.group(1)) if mm else "null"
            elif "orNull" in rest:
                dflt = "null"  # reforward "orNull": si no viene, NO se inyecta -> default del codigo
            else:
                dflt = "null"
            # El primer wins (los flags aparecen una vez).
            out.setdefault(flag, dflt)
    return out


def parse_java():
    """flag -> (default efectivo del codigo, fichero:linea)"""
    out = {}
    for path in JAVA_ROOT.rglob("*.java"):
        try:
            lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
        except OSError:
            continue
        for i, line in enumerate(lines, start=1):
            for m in RE_BOOL_GET.finditer(line):
                out.setdefault(m.group("flag"), ("false", f"{path.name}:{i}"))
            for m in RE_PARSE_PROP.finditer(line):
                dflt = m.group("dflt")
                eff = "true" if (dflt or "").strip().lower() == "true" else (
                    "false" if (dflt or "").strip().lower() == "false" else "null")
                out.setdefault(m.group("flag"), (eff, f"{path.name}:{i}"))
            for m in RE_INT_PROP.finditer(line):
                out.setdefault(m.group("flag"), (norm(m.group("dflt")), f"{path.name}:{i}"))
            for m in RE_FLOAT_PROP.finditer(line):
                out.setdefault(m.group("flag"), (norm(m.group("dflt")), f"{path.name}:{i}"))
    return out


def parse_autoconfig():
    """flag -> default del AUTO-CONFIG (config/organellium-engine.properties).

    El auto-config se escribe en la PRIMERA JUGADA y se APLICA en runtime
    (`System.setProperty`) -> en el JAR INSTALADO es la fuente de verdad de varios flags
    (motor.enabled=true si cores>=4, fastnoise, smoothSending, ferrumius).
    Si el Gradle inyecta la MISMA property con un default distinto, el auto-config NO puede
    aplicarla ("omitida por -D explicito") => el Gradle gana => dev != jar.
    """
    out = {}
    for rel in ("organellium-neoforge/run/config/organellium-engine.properties",
                "organellium-neoforge/src/main/resources/organellium-engine.properties"):
        path = REPO_ROOT / rel
        if not path.exists():
            continue
        try:
            text = path.read_text(encoding="utf-8", errors="replace")
        except OSError:
            continue
        for line in text.splitlines():
            line = line.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            key, val = line.split("=", 1)
            out.setdefault(key.strip(), norm(val))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--json", action="store_true")
    args = ap.parse_args()

    gradle = parse_gradle()
    java = parse_java()
    auto = parse_autoconfig()

    rows = []
    for flag in sorted(set(gradle) | set(java) | set(auto)):
        g = gradle.get(flag, "(no reforward)")
        j, where = java.get(flag), ""
        j = java.get(flag, ("(no leido en codigo)", ""))
        a = auto.get(flag, "(no en auto-config)")
        j, where = j
        diverge = False
        note = ""
        # 1) codigo vs gradle (el default que gana en dev vs el que gana en dev-inyectado)
        if g in ("true", "false") and j in ("true", "false") and g != j:
            diverge = True
            note = "DIVERGE codigo!=gradle"
        # 2) codigo vs auto-config (el default que gana en el JAR)
        elif a in ("true", "false") and j in ("true", "false") and a != j:
            diverge = True
            note = "DIVERGE codigo!=autoconfig (gana el jar)"
        elif g == "null" and j in ("true", "false"):
            note = "el codigo define el default (reforward orNull)"
        rows.append({"flag": flag, "gradle": g, "codigo": j, "autoconfig": a,
                     "donde": where, "diverge": diverge, "nota": note})

    div = [r for r in rows if r["diverge"]]
    if args.json:
        print(json.dumps({"rows": rows, "divergencias": len(div)}, indent=2))
    else:
        print("flag | gradle | codigo | autoconfig | nota")
        print("-" * 110)
        for r in rows:
            mark = "  <<< DIVERGE" if r["diverge"] else ""
            if r["diverge"] or r["nota"].startswith("el codigo define") or r["autoconfig"] not in ("(no en auto-config)",):
                print(f"{r['flag']} | {r['gradle']} | {r['codigo']} | {r['autoconfig']} | {r['nota']}{mark}")
        print("-" * 110)
        print(f"DIVERGENCIAS: {len(div)}")
        for r in div:
            print(f"  - {r['flag']}: gradle={r['gradle']} codigo={r['codigo']} autoconfig={r['autoconfig']}")
            print(f"      => DEV y JAR INSTALADO se comportan distinto ({r['nota']}).")
            print(f"         El juego que se juega NO es el que se midio en dev.")

    return 1 if div else 0


if __name__ == "__main__":
    sys.exit(main())
