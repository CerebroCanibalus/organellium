#!/usr/bin/env python3
"""
organellium-extract.py - Extractor de fuentes MC 1.21.1 decompiladas.
Diseno: legible + token-efficient + vista de SISTEMA (no solo clase individual).

Subcomandos:
  --list <regex>        Lista clases del jar que matchean regex (FQCN)
  --search <regex>      Lista clases cuyo nombre O contenido matchea regex
  --full <fqcn>         Extrae y muestra clase COMPLETA
  --signature <fqcn>    Extrae y muestra solo la firma (sin cuerpos de metodos)
  --info <fqcn>         Resumen 1-linea: pkg, extends, implements, #methods, #fields
  --system <pattern>    Agrupa todas las clases del pattern en una vista de sistema
  --topic <name>        Preset: surface | chunk-order | biome | worldgen-pipeline
  --grep <text>         Busca texto en contenido de clases extraidas (en out_dir)
  --jar <path>          Override del jar (default: auto-discovery)
  --out <dir>           Donde extraer (default: .opencode/tmp/mc-src)

Modos de salida (todos compactos para tokens):
  - Tablas markdown para --list/--search/--grep
  - Vista de firma colapsada para --signature/--system (cuerpos largos -> /* N lines */)
  - Solo headers de clase + firmas de miembros + firmas de metodos

ASCII puro. Solo stdlib.
"""
import argparse
import os
import re
import sys
import zipfile
from pathlib import Path


# --------------------------------------------------------------------------- #
# Jar discovery
# --------------------------------------------------------------------------- #

def find_jar(explicit=None):
    if explicit:
        p = Path(explicit)
        return p if p.exists() else None
    # Busca jars de MC decompilados en caches de gradle.
    # Neoform genera 'sourcesAndCompiledWithNeoForge_<hash>_output.jar' en
    # caches/neoformruntime/intermediate_results/.
    bases = [Path.home() / ".gradle" / "caches",
             Path.home() / "AppData" / "Local" / "gradle" / "caches"]
    patterns = ["sourcesAndCompiledWithNeoForge*output.jar",
                "neoformruntime*output.jar",
                "*neoform*runtime*.jar"]
    candidates = []
    for base in bases:
        if not base.exists():
            continue
        for pat in patterns:
            for p in base.rglob(pat):
                if p.suffix == ".jar":
                    candidates.append((p.stat().st_size, p))
    if not candidates:
        return None
    candidates.sort(reverse=True)
    return candidates[0][1]


# --------------------------------------------------------------------------- #
# Listado
# --------------------------------------------------------------------------- #

def list_classes(jar, regex=None):
    pat = re.compile(regex) if regex else None
    out = []
    with zipfile.ZipFile(jar) as z:
        for name in sorted(z.namelist()):
            if not name.endswith(".class"):
                continue
            fqcn = name.replace("/", ".").removesuffix(".class")
            if "net.minecraft" not in fqcn and "net/neoforged" not in fqcn:
                continue
            if pat is None or pat.search(fqcn):
                out.append((fqcn, name))
    return out


def search_content(out_dir, text, regex_name=False):
    """Busca texto/regex en archivos extraidos."""
    text_pat = re.compile(text)
    hits = []
    p = Path(out_dir)
    if not p.exists():
        return hits
    for f in sorted(p.rglob("*.java")):
        fqcn = str(f.relative_to(p)).replace("\\", ".").removesuffix(".java").replace("/", ".")
        try:
            content = f.read_text(encoding="utf-8")
        except Exception:
            continue
        for i, line in enumerate(content.splitlines(), 1):
            if text_pat.search(line):
                hits.append((fqcn, i, line.strip()[:140]))
    return hits


# --------------------------------------------------------------------------- #
# Extraccion
# --------------------------------------------------------------------------- #

def extract(jar, fqcn, out_dir):
    """Extrae una clase del jar a out_dir/<fqcn>.java. Retorna path o None."""
    Path(out_dir).mkdir(parents=True, exist_ok=True)
    path = fqcn.replace(".", "/")
    # Busca match exacto primero, luego con $ (inner classes)
    candidates = [path + ".java"]
    base = path.split("$")[0]
    candidates.append(base + ".java")  # clases en mismo archivo
    with zipfile.ZipFile(jar) as z:
        for entry in z.namelist():
            if entry.endswith(".java") and any(entry == c or entry.startswith(base) for c in candidates):
                target = Path(out_dir) / entry
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(z.read(entry))
                return target
    return None


def extract_many(jar, fqcns_or_patterns, out_dir):
    """Extrae varias clases. Patterns: si contiene '*', trata como regex."""
    extracted = []
    classes = []
    for p in fqcns_or_patterns:
        if "*" in p or "?" in p:
            classes.extend(c for c, _ in list_classes(jar, p))
        else:
            classes.append(p)
    seen = set()
    for fqcn in classes:
        if fqcn in seen:
            continue
        seen.add(fqcn)
        path = extract(jar, fqcn, out_dir)
        if path:
            extracted.append((fqcn, path))
    return extracted


# --------------------------------------------------------------------------- #
# Renderers (compactos, token-efficient)
# --------------------------------------------------------------------------- #

PACKAGE_RE = re.compile(r"^\s*package\s+[^;]+;", re.M)
IMPORT_RE = re.compile(r"^\s*import\s+[^;]+;", re.M)
BLANK_RE = re.compile(r"\n\s*\n+")

CLASS_HEADER_RE = re.compile(
    r"^\s*((?:@\w+(?:\([^)]*\))?\s*|"
    r"(?:public|private|protected|static|final|abstract|sealed|non-sealed)\s+)*)"
    r"(class|interface|record|enum|@interface)\s+(\w+)"
    r"(<[^>]+>)?"
    r"(\s+extends\s+[^{]+?)?"
    r"(\s+implements\s+[^{]+?)?"
    r"(\s+permits\s+[^{]+?)?"
    r"\s*\{"
)
METHOD_SIG_RE = re.compile(
    r"^\s*((?:@\w+(?:\([^)]*\))?\s*|"
    r"(?:public|private|protected|static|final|abstract|default|synchronized|native|"
    r"void|boolean|byte|char|short|int|long|float|double|<[^>]+>|[A-Z]\w*(?:<[^>]+>)?)\s+)*)"
    r"(\w+)\s*\([^)]*\)(\s+throws\s+[\w\.,\s]+)?\s*[{;]"
)


def render_signature(source_path, body_threshold=3, max_lines=400):
    """Vista compacta: headers de clase + firmas de miembros; metodos con cuerpo
    largo se colapsan a /* N lines */. Devuelve texto."""
    text = Path(source_path).read_text(encoding="utf-8", errors="replace")
    text = PACKAGE_RE.sub("", text)
    text = IMPORT_RE.sub("", text)
    lines = text.split("\n")
    out = []
    i = 0
    n = len(lines)
    cls_depth = 0
    method_depth = None  # brace depth al abrir metodo
    method_start = None

    def flush_method_collapse(start_idx, end_idx):
        body_lines = end_idx - start_idx - 1
        if body_lines > body_threshold:
            out.append(f"        {{ /* {body_lines} lines */ }}")
        else:
            for j in range(start_idx + 1, end_idx):
                out.append(lines[j])
            if out and out[-1].strip().endswith("}"):
                pass

    while i < n:
        line = lines[i]
        stripped = line.strip()
        # class header
        m = CLASS_HEADER_RE.match(line)
        if m:
            kind = m.group(2)
            name = m.group(3)
            extras = "".join((g or "") for g in m.group(5, 6, 7))
            out.append(f"{m.group(1)}{kind} {name}{extras} {{")
            cls_depth += 1
            i += 1
            continue
        # cierre de clase
        if stripped == "}" and cls_depth > 0:
            cls_depth -= 1
            out.append(line)
            i += 1
            continue
        # method signature
        m = METHOD_SIG_RE.match(line)
        if m and cls_depth > 0 and not stripped.startswith("//"):
            out.append(line)
            # rastrear cuerpo
            if line.rstrip().endswith("{"):
                method_start = i
                depth = 0
                j = i
                while j < n:
                    opened = lines[j].count("{")
                    closed = lines[j].count("}")
                    depth += opened - closed
                    if depth == 0 and j > i:
                        # metodo cerrado
                        body_lines = j - i - 1
                        if body_lines > body_threshold:
                            # reemplazar cuerpo colapsado
                            indent = re.match(r"\s*", line).group(0)
                            out[-1] = line.replace("{", "{") + f" /* {body_lines} lines */"
                        else:
                            for k in range(i + 1, j):
                                out.append(lines[k])
                            if j < n:
                                out.append(lines[j])
                        i = j + 1
                        method_start = None
                        break
                    j += 1
                else:
                    i = n
            else:
                i += 1
            continue
        # comentarios de clase y lineas vacias: colapsar
        if not stripped:
            if out and out[-1].strip():
                out.append("")
            i += 1
            continue
        # resto: mantener
        out.append(line)
        i += 1

    text = "\n".join(out)
    text = BLANK_RE.sub("\n", text)
    lines2 = text.split("\n")
    if len(lines2) > max_lines:
        text = "\n".join(lines2[:max_lines]) + f"\n\n/* ... truncated ({len(lines2) - max_lines} more lines) ... */"
    return text


def render_info(source_path):
    """Resumen 1-linea: pkg, kind, extends, implements, #methods."""
    text = Path(source_path).read_text(encoding="utf-8", errors="replace")
    pkg = re.search(r"package\s+([\w\.]+)\s*;", text)
    pkg = pkg.group(1) if pkg else "?"
    text = PACKAGE_RE.sub("", text)
    text = IMPORT_RE.sub("", text)
    m = CLASS_HEADER_RE.search(text)
    if not m:
        return f"{pkg}/<no class>"
    kind = m.group(2)
    name = m.group(3)
    extends = (m.group(5) or "").strip()
    impls = (m.group(6) or "").strip()
    methods = len(re.findall(r"\)\s*(throws\s+[\w\.,\s]+)?\s*[{;]", text))
    return f"{pkg}.{name} | {kind} | ext={extends or '-'} impl={impls or '-'} | ~{methods} methods"


# --------------------------------------------------------------------------- #
# Topics (presets)
# --------------------------------------------------------------------------- #

TOPICS = {
    "surface": [
        "net.minecraft.world.level.levelgen.SurfaceRules",
        "net.minecraft.world.level.levelgen.SurfaceSystem",
        "net.minecraft.data.worldgen.SurfaceRuleData",
    ],
    "chunk-order": [
        "net.minecraft.server.level.ChunkTaskPriorityQueue",
        "net.minecraft.server.level.ChunkTaskPriorityQueueSorter",
        "net.minecraft.server.level.DistanceManager",
        "net.minecraft.server.level.ChunkMap",
        "net.minecraft.server.level.ChunkHolder",
        "net.minecraft.server.level.ChunkTracker",
    ],
    "biome": [
        "net.minecraft.world.level.biome.BiomeManager",
        "net.minecraft.world.level.biome.BiomeSource",
        "net.minecraft.world.level.biome.BiomeZoomer",
        "net.minecraft.world.level.biome.MultiNoiseUtil",
        "net.minecraft.world.level.biome.Climate",
    ],
    "worldgen-pipeline": [
        "net.minecraft.world.level.chunk.status.ChunkStatus",
        "net.minecraft.world.level.chunk.status.ChunkStep",
        "net.minecraft.world.level.chunk.status.ChunkDependencies",
        "net.minecraft.world.level.chunk.status.ChunkStatusTask",
        "net.minecraft.server.level.GenerationChunkHolder",
        "net.minecraft.world.level.chunk.status.WorldGenContext",
    ],
}


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #

def main():
    ap = argparse.ArgumentParser(
        prog="organellium-extract",
        description="Extractor MC 1.21.1 (legible, token-efficient, vista de sistema).",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument("--jar", help="Override del jar")
    ap.add_argument("--out", default=".opencode/tmp/mc-src", help="Directorio de extraccion")
    g = ap.add_mutually_exclusive_group()
    g.add_argument("--list", metavar="REGEX", help="Listar clases que matchean")
    g.add_argument("--search", metavar="REGEX", help="Listar clases (nombre o contenido)")
    g.add_argument("--full", metavar="FQCN", help="Extraer y mostrar clase completa")
    g.add_argument("--signature", metavar="FQCN", help="Extraer y mostrar firma compacta")
    g.add_argument("--info", metavar="FQCN", help="Resumen 1-linea")
    g.add_argument("--system", metavar="PATTERN", help="Vista de sistema: agrupa clases del pattern")
    g.add_argument("--topic", metavar="NAME", choices=list(TOPICS), help="Preset: surface|chunk-order|biome|worldgen-pipeline")
    g.add_argument("--grep", metavar="TEXT", help="Buscar texto en clases extraidas (en --out)")
    args = ap.parse_args()

    jar = find_jar(args.jar)
    if not jar:
        print("ERROR: no se encontro jar de neoformruntime. Especifica --jar.", file=sys.stderr)
        sys.exit(1)
    print(f"# jar: {jar} ({jar.stat().st_size // 1024} KB)\n", file=sys.stderr)

    if args.list:
        rows = list_classes(jar, args.list)
        for fqcn, name in rows:
            print(fqcn)
        print(f"\n({len(rows)} clases)", file=sys.stderr)
        return

    if args.search:
        # nombre
        rows = [(fqcn, "") for fqcn, _ in list_classes(jar, args.search)]
        # contenido (requiere extraccion previa)
        hits = search_content(args.out, args.search)
        if hits:
            print(f"# {len(hits)} hits en contenido (de clases en {args.out}):\n")
            for fqcn, line, text in hits[:50]:
                print(f"  {fqcn}:{line}  {text}")
        print(f"\n# {len(rows)} clases con nombre matching:")
        for fqcn, _ in rows:
            print(fqcn)
        return

    if args.full:
        path = extract(jar, args.full, args.out)
        if not path:
            print(f"ERROR: clase no encontrada: {args.full}", file=sys.stderr)
            sys.exit(2)
        print(path.read_text(encoding="utf-8"))
        return

    if args.signature:
        path = extract(jar, args.signature, args.out)
        if not path:
            print(f"ERROR: clase no encontrada: {args.signature}", file=sys.stderr)
            sys.exit(2)
        print(render_signature(path))
        return

    if args.info:
        path = extract(jar, args.info, args.out)
        if not path:
            print(f"ERROR: clase no encontrada: {args.info}", file=sys.stderr)
            sys.exit(2)
        print(render_info(path))
        return

    if args.system:
        rows = [fqcn for fqcn, _ in list_classes(jar, args.system)]
        if not rows:
            print(f"ERROR: ningun match para {args.system!r}", file=sys.stderr)
            sys.exit(2)
        # Agrupa por archivo fuente: inner classes (con $) viven en el archivo
        # del outer class. Mostrar info unica por archivo + lista de inner.
        by_file = {}
        for fqcn in rows:
            outer = fqcn.split("$")[0]
            by_file.setdefault(outer, []).append(fqcn)
        print(f"# SISTEMA: {args.system} ({len(rows)} clases, {len(by_file)} archivos)\n")
        for outer, inners in sorted(by_file.items()):
            p = extract(jar, outer, args.out)
            if not p:
                continue
            print(f"=== {outer} ===")
            print(render_info(p))
            if len(inners) > 1:
                inner_names = [i.split("$")[-1] for i in inners[1:]]
                print(f"  + {len(inners)-1} inner: {', '.join(inner_names[:8])}")
                if len(inner_names) > 8:
                    print(f"    ... +{len(inner_names)-8} mas")
            print()
        # firmas de los archivos principales (top 5 por tamano)
        sizes = []
        for outer in by_file:
            p = extract(jar, outer, args.out)
            if p and p.exists():
                sizes.append((p.stat().st_size, outer, p))
        sizes.sort(reverse=True)
        print("# Firmas (los 5 archivos mas grandes):\n")
        for _, outer, path in sizes[:5]:
            print(f"--- {outer} ---")
            print(render_signature(path, max_lines=100))
            print()
        return

    if args.topic:
        fqcns = TOPICS[args.topic]
        print(f"# TOPIC: {args.topic} ({len(fqcns)} clases)\n")
        by_file = {}
        for fqcn in fqcns:
            outer = fqcn.split("$")[0]
            by_file.setdefault(outer, []).append(fqcn)
        for outer, inners in sorted(by_file.items()):
            extracted = extract_many(jar, [outer], args.out)
            if not extracted:
                continue
            _, path = extracted[0]
            print(f"=== {outer} ===")
            print(render_info(path))
            if len(inners) > 1:
                inner_names = [i.split("$")[-1] for i in inners[1:]]
                print(f"  + {len(inners)-1} inner: {', '.join(inner_names)}")
            print()
        print("# Firmas:\n")
        for outer in sorted(by_file):
            extracted = extract_many(jar, [outer], args.out)
            if extracted:
                _, path = extracted[0]
                print(f"--- {outer} ---")
                print(render_signature(path, max_lines=100))
                print()
        return

    if args.grep:
        hits = search_content(args.out, args.grep)
        if not hits:
            print(f"(sin hits en {args.out})", file=sys.stderr)
            return
        for fqcn, line, text in hits:
            print(f"{fqcn}:{line}: {text}")
        return

    ap.print_help()


if __name__ == "__main__":
    main()
