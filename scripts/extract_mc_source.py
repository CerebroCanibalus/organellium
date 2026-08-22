#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
extract_mc_source.py — Extrae fuentes decompiladas de Minecraft del jar local.

FUENTE MAXIMA DE CONOCIMIENTO TECNICO del proyecto (regla AGENTS.md):
el jar `sourcesAndCompiledWithNeoForge_*_output.jar` en
%USERPROFILE%\\.gradle\\caches\\neoformruntime\\intermediate_results\\
contiene el codigo EXACTO que corre el juego (1.21.1 + mappings Mojang +
NeoForge). Ante cualquier duda sobre vanilla (firmas, threading, algoritmos),
extraer de aqui — NO adivinar ni buscar en linea versiones distintas.

Uso:
  python scripts/extract_mc_source.py ChunkStatusTasks
  python scripts/extract_mc_source.py net.minecraft.world.level.levelgen.SurfaceSystem
  python scripts/extract_mc_source.py --list Surface          # listar clases que matchean
  python scripts/extract_mc_source.py --jar <ruta> ChunkStep  # jar alternativo

Salida: .opencode/tmp/mc-src/<NombreClase>.java (+ ruta completa impresa)
"""
import sys, os, glob, zipfile

CACHE = os.path.join(os.environ.get("USERPROFILE", ""), ".gradle", "caches",
                     "neoformruntime", "intermediate_results")
OUTDIR = os.path.join(".opencode", "tmp", "mc-src")


def find_jar(explicit=None):
    if explicit:
        return explicit
    jars = glob.glob(os.path.join(CACHE, "sourcesAndCompiledWithNeoForge_*_output.jar"))
    if not jars:
        raise SystemExit(f"ERROR: no hay jar de fuentes en {CACHE}")
    return max(jars, key=os.path.getmtime)


def norm(name):
    """Acepta 'a.b.c.Clase' o 'Clase' -> ruta interna del jar."""
    return name.replace(".", "/") + ".java"


def main():
    args = sys.argv[1:]
    jar_path = None
    if "--jar" in args:
        i = args.index("--jar")
        jar_path = args[i + 1]
        del args[i:i + 2]
    if not args:
        raise SystemExit(__doc__)

    listing = args[0] == "--list"
    if listing and len(args) < 2:
        raise SystemExit("ERROR: --list requiere un patron (ej: --list Surface)")
    pattern = args[1] if listing else None
    target = args[0] if not listing else None

    jar = find_jar(jar_path)
    print(f"Jar: {os.path.basename(jar)}")

    with zipfile.ZipFile(jar) as z:
        names = z.namelist()
        if listing:
            key = pattern.lower()
            hits = [n for n in names if n.endswith(".java") and key in n.lower()]
            for h in sorted(hits)[:60]:
                print(" ", h)
            print(f"({len(hits)} matches)")
            return
        path = norm(target)
        if path not in names:
            # fallback: buscar por sufijo de nombre simple
            short = path.split("/")[-1]
            cands = [n for n in names if n.endswith("/" + short)]
            if len(cands) == 1:
                path = cands[0]
            elif not cands:
                raise SystemExit(f"ERROR: {target} no esta en el jar (busca con --list)")
            else:
                raise SystemExit(f"ERROR: ambiguo, candidatos:\n  " + "\n  ".join(cands))
        os.makedirs(OUTDIR, exist_ok=True)
        out = os.path.join(OUTDIR, os.path.basename(path))
        with z.open(path) as src, open(out, "w", encoding="utf-8") as dst:
            dst.write(src.read().decode("utf-8"))
        print(f"Extraido: {path} -> {out}")


if __name__ == "__main__":
    main()
