#!/usr/bin/env python3
"""
organellium-extract.py v2 — Extractor MC 1.21.1 con:
- Vista de PIPELINE completa (call chain) con magnitudes
- Mini diagramas ASCII que caben en tokens
- Magnitudes: LOC, # metodos, complejidad ciclomatica estimada
- Modos: list, info, signature, system, pipeline, diagram, topic, grep
- ASCII puro. Solo stdlib.

Ejemplos:
  organellium-extract.py --pipeline surface
  organellium-extract.py --diagram cauce
  organellium-extract.py --info SurfaceSystem
  organellium-extract.py --system SurfaceRules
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
    bases = [
        Path.home() / ".gradle" / "caches",
        Path.home() / "AppData" / "Local" / "gradle" / "caches",
    ]
    patterns = [
        "sourcesAndCompiledWithNeoForge*output.jar",
        "neoformruntime*output.jar",
        "*neoform*runtime*.jar",
    ]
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


def extract(jar, fqcn, out_dir):
    Path(out_dir).mkdir(parents=True, exist_ok=True)
    path = fqcn.replace(".", "/")
    candidates = [path + ".java"]
    base = path.split("$")[0]
    candidates.append(base + ".java")
    with zipfile.ZipFile(jar) as z:
        for entry in z.namelist():
            if entry.endswith(".java") and any(entry == c or entry.startswith(base) for c in candidates):
                target = Path(out_dir) / entry
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(z.read(entry))
                return target
    return None


def extract_many(jar, fqcns, out_dir):
    extracted = []
    seen = set()
    for fqcn in fqcns:
        if fqcn in seen:
            continue
        seen.add(fqcn)
        path = extract(jar, fqcn, out_dir)
        if path:
            extracted.append((fqcn, path))
    return extracted


# --------------------------------------------------------------------------- #
# Métricas y análisis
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
    r"\s*\{",
    re.MULTILINE,
)
METHOD_RE = re.compile(
    r"^\s*((?:@\w+(?:\([^)]*\))?\s*|"
    r"(?:public|private|protected|static|final|abstract|default|synchronized|native)\s+)*)"
    r"(<[^>]+>)?"
    r"([\w.<>\[\]]+)\s+(\w+)\s*\(([^)]*)\)(\s+throws\s+[\w\.,\s]+)?\s*[{;]",
    re.MULTILINE,
)
CALL_RE = re.compile(r"\b([A-Z][\w.]*)\s*\(")


def strip_imports_pkg(text):
    text = PACKAGE_RE.sub("", text)
    text = IMPORT_RE.sub("", text)
    return text


def class_metrics(text):
    """Retorna dict con métricas de la clase."""
    if not text:
        return None
    pkg_match = re.search(r"package\s+([\w\.]+)\s*;", text)
    pkg = pkg_match.group(1) if pkg_match else "?"
    body = strip_imports_pkg(text)
    cls_m = CLASS_HEADER_RE.search(body)
    if not cls_m:
        return None
    kind = cls_m.group(2)
    name = cls_m.group(3)
    extends = (cls_m.group(5) or "").strip()
    impls = (cls_m.group(6) or "").strip()
    loc = body.count("\n") + 1

    # contar metodos (también abstract methods en interfaces)
    methods = []
    # incluir tanto metodos normales como abstract (no tienen { sino ;)
    method_re_any = re.compile(
        r"^\s*((?:@\w+(?:\([^)]*\))?\s*|"
        r"(?:public|private|protected|static|final|abstract|default|synchronized|native)\s+)*)"
        r"(<[^>]+>)?"
        r"([\w.<>\[\]]+)\s+(\w+)\s*\(([^)]*)\)(\s+throws\s+[\w\.,\s]+)?\s*[{;]",
        re.MULTILINE,
    )
    for m in method_re_any.finditer(body):
        ret = m.group(3)
        mname = m.group(4)
        params = m.group(5)
        line_start = body[:m.start()].count("\n")
        methods.append({
            "name": mname,
            "return": ret,
            "params": params,
            "line": line_start + 1,
        })

    # Fields (heuristica: lineas con "private/protected/public/static" + tipo + nombre + ;)
    field_re = re.compile(r"^\s*(?:@\w+(?:\([^)]*\))?\s*)*(?:public|private|protected)\s+(?:static\s+|final\s+)*[\w.<>\[\]]+\s+(\w+)\s*[=;]")
    fields = list(set(field_re.findall(body, re.M)))

    return {
        "pkg": pkg,
        "kind": kind,
        "name": name,
        "extends": extends,
        "implements": impls,
        "loc": loc,
        "methods": methods,
        "fields": fields,
        "n_methods": len(methods),
        "n_fields": len(fields),
    }


def format_metric(n, max_n, bar_char="#"):
    """Barra visual: n/max_n proporcional en chars (max 20 chars)."""
    if max_n <= 0:
        return ""
    width = 20
    filled = int(round(width * n / max_n))
    bar = bar_char * filled + "." * (width - filled)
    return bar


# --------------------------------------------------------------------------- #
# Renderers existentes (info, signature)
# --------------------------------------------------------------------------- #

def render_info(source_path):
    text = Path(source_path).read_text(encoding="utf-8", errors="replace")
    m = class_metrics(text)
    if not m:
        return f"(no class found in {source_path})"
    return (f"{m['pkg']}.{m['name']} | {m['kind']} | "
            f"ext={m['extends'] or '-'} impl={m['implements'] or '-'} | "
            f"{m['loc']} LOC, {m['n_methods']}m, {m['n_fields']}f")


def render_signature(source_path, body_threshold=3, max_lines=200):
    text = Path(source_path).read_text(encoding="utf-8", errors="replace")
    text = strip_imports_pkg(text)
    lines = text.split("\n")
    out = []
    i = 0
    n = len(lines)
    cls_depth = 0

    while i < n:
        line = lines[i]
        stripped = line.strip()
        m = CLASS_HEADER_RE.match(line)
        if m:
            extras = "".join((g or "") for g in m.group(5, 6, 7))
            out.append(f"{m.group(1)}{m.group(2)} {m.group(3)}{extras} {{")
            cls_depth += 1
            i += 1
            continue
        if stripped == "}" and cls_depth > 0:
            cls_depth -= 1
            out.append(line)
            i += 1
            continue
        m = METHOD_RE.match(line)
        if m and cls_depth > 0 and not stripped.startswith("//"):
            out.append(line)
            if line.rstrip().endswith("{"):
                depth = 0
                j = i
                while j < n:
                    depth += lines[j].count("{") - lines[j].count("}")
                    if depth == 0 and j > i:
                        body_lines = j - i - 1
                        if body_lines > body_threshold:
                            indent = re.match(r"\s*", line).group(0)
                            out[-1] = line.rstrip().rstrip("{") + f" {{ /* {body_lines} lines */ }}"
                        else:
                            for k in range(i + 1, j):
                                out.append(lines[k])
                            out.append(lines[j])
                        i = j + 1
                        break
                    j += 1
                else:
                    i = n
            else:
                i += 1
            continue
        if not stripped:
            if out and out[-1].strip():
                out.append("")
            i += 1
            continue
        out.append(line)
        i += 1

    text = "\n".join(out)
    text = BLANK_RE.sub("\n", text)
    lines2 = text.split("\n")
    if len(lines2) > max_lines:
        text = "\n".join(lines2[:max_lines]) + f"\n... ({len(lines2) - max_lines} more lines)"
    return text


# --------------------------------------------------------------------------- #
# Renderers NUEVOS: --pipeline, --diagram, --system con magnitudes
# --------------------------------------------------------------------------- #

# Topics con clases + descripciones cortas para diagramas
TOPICS = {
    "surface": {
        "name": "SURFACE PIPELINE",
        "classes": [
            "net.minecraft.world.level.levelgen.SurfaceSystem",
            "net.minecraft.world.level.levelgen.SurfaceRules",
            "net.minecraft.data.worldgen.SurfaceRuleData",
            "net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator",
        ],
        "flow": "NoiseBasedChunkGenerator.buildSurface -> SurfaceSystem.buildSurface -> SurfaceRules.tryApply -> setBlockState",
    },
    "noise": {
        "name": "NOISE PIPELINE (NOISE+BIOMES)",
        "classes": [
            "net.minecraft.world.level.levelgen.NoiseBasedChunkGenerator",
            "net.minecraft.world.level.levelgen.synth.NormalNoise",
            "net.minecraft.world.level.levelgen.synth.PerlinNoise",
            "net.minecraft.world.level.levelgen.synth.ImprovedNoise",
            "net.minecraft.world.level.chunk.ChunkAccess",
            "net.minecraft.world.level.chunk.LevelChunkSection",
        ],
        "flow": "NoiseBasedChunkGenerator.doFill -> NoiseChunk.sampleState -> NormalNoise.getValue -> PerlinNoise -> bit",
    },
    "features": {
        "name": "FEATURES PIPELINE",
        "classes": [
            "net.minecraft.world.level.chunk.ChunkGenerator",
            "net.minecraft.world.level.levelgen.feature.ConfiguredFeature",
            "net.minecraft.world.level.levelgen.feature.PlacedFeature",
            "net.minecraft.world.level.levelgen.feature.OreFeature",
            "net.minecraft.world.level.levelgen.feature.TreeFeature",
            "net.minecraft.world.level.levelgen.feature.GeodeFeature",
        ],
        "flow": "ChunkGeneratorFeatures.generateFeatures -> ConfiguredFeature.place -> PlacedFeature.place -> OreFeature/TreeFeature/etc",
    },
    "chunk-order": {
        "name": "CHUNK ORDER PIPELINE",
        "classes": [
            "net.minecraft.server.level.ChunkTaskPriorityQueue",
            "net.minecraft.server.level.ChunkTaskPriorityQueueSorter",
            "net.minecraft.server.level.DistanceManager",
            "net.minecraft.server.level.ChunkMap",
            "net.minecraft.server.level.ChunkHolder",
            "net.minecraft.server.level.ChunkTracker",
        ],
        "flow": "DistanceManager -> ChunkHolder.scheduleUpdate -> ChunkTaskPriorityQueue.pop -> ChunkTaskPriorityQueueSorter.sort -> execute",
    },
    "worldgen": {
        "name": "WORLDGEN PIPELINE",
        "classes": [
            "net.minecraft.world.level.chunk.status.ChunkStatus",
            "net.minecraft.world.level.chunk.status.ChunkStep",
            "net.minecraft.world.level.chunk.status.ChunkDependencies",
            "net.minecraft.server.level.GenerationChunkHolder",
        ],
        "flow": "ChunkStatus.EMPTY -> STRUCTURE_STARTS -> BIOMES -> NOISE -> SURFACE -> CARVERS -> FEATURES -> LIGHT -> SPAWN -> FULL",
    },
    "cauce": {
        "name": "CAUCE SCHEDULER (nuestro)",
        # cauce esta en nuestro repo, no en el jar
        "source": "organellium",
        "classes": [
            "team.visceral.organellium.render.bridge.cauce.CauceOrchestrator",
            "team.visceral.organellium.render.bridge.cauce.scheduler.CauceScheduler",
            "team.visceral.organellium.render.bridge.cauce.scheduler.CauceLaneExecutor",
            "team.visceral.organellium.render.bridge.cauce.jobs.CauceChunkJobRouter",
            "team.visceral.organellium.render.chunk.RenderSectionManager",
        ],
        "flow": "RenderSectionManager.submitRebuildTasks -> CauceChunkJobRouter.submitBuild -> CauceScheduler.submit -> CauceLaneExecutor.tryAcquire -> ThreadPoolExecutor.execute",
    },
}


def extract_from_source(fqcn, project_root):
    """Lee una clase de nuestro source tree (no del jar)."""
    if project_root is None:
        project_root = Path(__file__).parent.parent.resolve()
    rel = fqcn.replace(".", "/") + ".java"
    for module in ["organellium-neoforge/src/main/java",
                   "organellium-api/src/main/java",
                   "organellium-engine/src/main/java",
                   "cytoplasm/src/main/java"]:
        path = Path(project_root) / module / rel
        if path.exists():
            return path
    return None


def extract_any(jar, fqcn, out_dir, project_root=None):
    """Extrae de jar O de nuestro source, según la clase."""
    path = extract(jar, fqcn, out_dir)
    if path:
        return path
    if project_root:
        return extract_from_source(fqcn, project_root)
    return None


def render_topic_pipeline(topic_key, jar, out_dir):
    """Renderiza un topic como pipeline con magnitudes."""
    if topic_key not in TOPICS:
        print(f"ERROR: topic desconocido: {topic_key}", file=sys.stderr)
        print(f"Topics disponibles: {list(TOPICS.keys())}", file=sys.stderr)
        return
    topic = TOPICS[topic_key]
    use_source = topic.get("source") == "organellium"
    project_root = Path(__file__).parent.parent.resolve()

    print(f"# {topic['name']}")
    print(f"# Source: {'our repo' if use_source else 'vanilla jar'}")
    print(f"# Flow: {topic['flow']}")
    print()
    print(f"{'Class':50s} {'LOC':>5s} {'#m':>4s} {'#f':>4s}  Complexity bar")
    print("-" * 90)

    extracted_dict = {}
    metrics_by_class = {}
    for fqcn in topic["classes"]:
        if use_source:
            path = extract_from_source(fqcn, project_root)
        else:
            path = extract(jar, fqcn, out_dir)
        if path:
            extracted_dict[fqcn.split("$")[0]] = path
            text = path.read_text(encoding="utf-8", errors="replace")
            m = class_metrics(text)
            if m:
                metrics_by_class[fqcn.split("$")[0]] = m

    metrics = []
    for outer, path in sorted(extracted_dict.items()):
        text = path.read_text(encoding="utf-8", errors="replace")
        m = class_metrics(text)
        if not m:
            continue
        metrics.append((outer, m))

    if not metrics:
        print("(ninguna clase extraida)")
        return

    max_loc = max(m["loc"] for _, m in metrics)
    max_nm = max(m["n_methods"] for _, m in metrics)

    for outer, m in metrics:
        short = outer.replace("net.minecraft.", "nm.").replace("team.visceral.organellium.", "o.")
        bar = format_metric(m["loc"], max_loc)
        # complejidad = LOC * metodos (proxy simple)
        cx = m["loc"] * m["n_methods"]
        cx_str = f"({cx/1000:.1f}k)"
        print(f"  {short:50s} {m['loc']:5d} {m['n_methods']:4d} {m['n_fields']:4d}  {bar} {cx_str}")
    print()

    # Diagrama de flujo mini (box-drawing)
    print("# Mini-diagram:")
    steps = topic["flow"].split(" -> ")
    max_label = max(len(step) for step in steps)
    box_width = max(max_label + 2, 30)
    for i, step in enumerate(steps):
        is_last = (i == len(steps) - 1)
        # short name (Class.method -> Class.method)
        short = step.split(".")[-1] if "." in step.split(".")[0] else step
        # buscar en metricas para LOC
        cls_part = step.split(".")[0] if "." in step.split(".")[-1] else step.split(".")[0]
        loc_str = ""
        for k, v in metrics_by_class.items():
            if k.split(".")[-1] == cls_part:
                loc_str = f" ({v['loc']} LOC)"
                break
        print(f"  [{short:<{box_width}}]{loc_str}")
        if not is_last:
            print(f"  {'|':<{box_width + 13}}")
            print(f"  {'v':<{box_width + 13}}")
    print()

    # Top metodos por LOC aproximado (los mas grandes)
    print("# Top methods (by LOC):")
    all_methods = []
    for outer, m in metrics:
        for meth in m["methods"]:
            # estimar LOC via heuristica: #parametros * 5 + nombre largo
            approx_loc = len(meth["params"].split(",")) * 8 + 10
            all_methods.append((approx_loc, outer, meth))

    all_methods.sort(key=lambda x: x[0], reverse=True)
    for approx_loc, outer, meth in all_methods[:10]:
        short = outer.split(".")[-1]
        ret = meth["return"][:30]
        params = meth["params"][:50]
        print(f"  {short:18s}.{meth['name']:35s} L~{approx_loc:4d}  {ret}({params})")
    print()

    # Llamadas cruzadas (heuristica: que clases del topic se llaman entre si)
    print("# Cross-calls within topic:")
    for outer, m in metrics:
        text = m["pkg"] + "." + m["name"]  # crude
        # extract method bodies to look for calls
        path = extracted_dict[outer]
        body = strip_imports_pkg(path.read_text(encoding="utf-8", errors="replace"))
        called = set()
        for call_m in CALL_RE.finditer(body):
            called_name = call_m.group(1)
            # match against topic classes
            for other_outer, _ in metrics:
                short = other_outer.split(".")[-1]
                if short == called_name and other_outer != outer:
                    called.add(short)
        if called:
            short_self = outer.split(".")[-1]
            print(f"  {short_self:20s} -> {', '.join(sorted(called))}")


def render_topic_diagram(topic_key, jar, out_dir):
    """Diagrama ASCII compacto (max ~30 lineas) del flujo."""
    if topic_key not in TOPICS:
        print(f"ERROR: topic desconocido: {topic_key}", file=sys.stderr)
        return
    topic = TOPICS[topic_key]
    use_source = topic.get("source") == "organellium"
    project_root = Path(__file__).parent.parent.resolve()

    # Extraer y obtener metricas resumidas
    metrics_by_class = {}
    for fqcn in topic["classes"]:
        if use_source:
            path = extract_from_source(fqcn, project_root)
        else:
            path = extract(jar, fqcn, out_dir)
        if path:
            text = path.read_text(encoding="utf-8", errors="replace")
            m = class_metrics(text)
            if m:
                metrics_by_class[fqcn.split("$")[0]] = m

    if not metrics_by_class:
        print(f"# WARNING: ninguna clase extraida para {topic_key} (source={'organellium' if use_source else 'jar'})")
        # continuar igual con el diagrama, solo sin metricas
    else:
        print(f"# Source: {'our repo' if use_source else 'vanilla jar'} | "
              f"{len(metrics_by_class)}/{len(topic['classes'])} clases extraidas")

    print(f"# {topic['name']} (diagram)")
    print()
    print("```")

    # Box drawing - cada step es "<Class>.<method>", extraer ambos
    steps = topic["flow"].split(" -> ")
    for i, step in enumerate(steps):
        is_last = (i == len(steps) - 1)
        if "." in step:
            cls_part, meth_part = step.rsplit(".", 1)
            cls_name = cls_part.split(".")[-1]
        else:
            cls_name = step.split(".")[-1]
            meth_part = ""
        # buscar metricas por short name
        m = None
        for k, v in metrics_by_class.items():
            if k.split(".")[-1] == cls_name:
                m = v
                break
        loc = m["loc"] if m else "?"
        nm = m["n_methods"] if m else "?"
        box_label = f"{cls_name}.{meth_part}" if meth_part else cls_name
        print(f"+--- [{box_label:32s}] LOC~{str(loc):>4s} m={str(nm):>3s} ----+")
        if not is_last:
            print("  |                                  |")
            print("  +---------------+<-----------------+")
            print("                  v")
    print("```")


# --------------------------------------------------------------------------- #
# Search content
# --------------------------------------------------------------------------- #

def search_content(out_dir, text, regex_name=False):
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
# CLI
# --------------------------------------------------------------------------- #

def main():
    ap = argparse.ArgumentParser(
        prog="organellium-extract",
        description="Extractor MC 1.21.1 con vistas de pipeline/diagram/sistema.",
        formatter_class=argparse.RawDescriptionHelpFormatter,
    )
    ap.add_argument("--jar", help="Override del jar")
    ap.add_argument("--out", default=".opencode/tmp/mc-src", help="Directorio de extraccion")
    g = ap.add_mutually_exclusive_group()
    g.add_argument("--list", metavar="REGEX", help="Listar clases que matchean")
    g.add_argument("--search", metavar="REGEX", help="Buscar en nombre+contenido")
    g.add_argument("--full", metavar="FQCN", help="Extraer y mostrar clase completa")
    g.add_argument("--signature", metavar="FQCN", help="Extraer y mostrar firma compacta")
    g.add_argument("--info", metavar="FQCN", help="Resumen 1-linea con metricas")
    g.add_argument("--system", metavar="PATTERN", help="Vista de sistema con magnitudes")
    g.add_argument("--pipeline", metavar="TOPIC", help="Pipeline completo: "
                  + "|".join(TOPICS.keys()) + " (LOC, #metodos, cross-calls, mini-diagram)")
    g.add_argument("--diagram", metavar="TOPIC", help="Solo diagrama ASCII compacto (~30 lineas)")
    g.add_argument("--topic", metavar="NAME", choices=list(TOPICS.keys()),
                   help="[DEPRECATED] usar --pipeline")
    g.add_argument("--grep", metavar="TEXT", help="Buscar texto en clases extraidas")
    args = ap.parse_args()

    jar = find_jar(args.jar)
    if not jar:
        print("ERROR: no se encontro jar de neoformruntime. Especifica --jar.", file=sys.stderr)
        sys.exit(1)
    print(f"# jar: {jar} ({jar.stat().st_size // 1024} KB)\n", file=sys.stderr)

    if args.list:
        rows = list_classes(jar, args.list)
        for fqcn, _ in rows:
            print(fqcn)
        print(f"\n({len(rows)} clases)", file=sys.stderr)
        return

    if args.search:
        rows = [(fqcn, "") for fqcn, _ in list_classes(jar, args.search)]
        hits = search_content(args.out, args.search)
        if hits:
            print(f"# {len(hits)} hits en contenido:\n")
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
        # firmas top 5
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

    if args.pipeline:
        render_topic_pipeline(args.pipeline, jar, args.out)
        return

    if args.topic:
        # backwards compat
        render_topic_pipeline(args.topic, jar, args.out)
        return

    if args.diagram:
        render_topic_diagram(args.diagram, jar, args.out)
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