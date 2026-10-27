#!/usr/bin/env python3
"""
audit_inventory.py — FASE 0 AUDITORÍA ARQUITECTÓNICA (Fase A)

Compara cada archivo .java de Organellium contra el upstream Embeddium 1.0.15
y lo clasifica como:
  - DELTA: archivo NO existe en upstream → es nuestro
  - UPSTREAM: archivo IDÉNTICO al upstream → heredado sin modificar
  - HYBRID: archivo EXISTE en upstream pero MODIFICADO → upstream + nuestro delta
  - UNKNOWN: archivo existe en upstream pero no podemos comparar (sha256 no disponible)

Output: build/audit.json con metadatos completos por archivo
        build/audit_report.txt resumen legible

Uso:
    python scripts/audit_inventory.py
    python scripts/audit_inventory.py --output build/audit.json
    python scripts/audit_inventory.py --upstream <path_to_embeddium_src>
"""
import argparse
import hashlib
import json
import os
import sys
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path

# Rutas por defecto (asume que el script corre desde la raíz del proyecto)
PROJECT_ROOT = Path(__file__).parent.parent.resolve()
ORGANELLIUM_SRC = PROJECT_ROOT / "organellium-neoforge" / "src" / "main" / "java"
ORGANELLIUM_API_SRC = PROJECT_ROOT / "organellium-api" / "src" / "main" / "java"
ORGANELLIUM_ENGINE_SRC = PROJECT_ROOT / "organellium-engine" / "src" / "main" / "java"
CYTOPLASM_SRC = PROJECT_ROOT / "cytoplasm" / "src" / "main" / "java"

# Por defecto asumimos upstream = Embeddium 1.0.15
# Se puede sobreescribir con --upstream <path>
DEFAULT_UPSTREAM_PATH = PROJECT_ROOT / ".." / "embeddium-upstream" / "src" / "main" / "java"


def compute_sha256(path: Path) -> str:
    """SHA256 de un archivo."""
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(8192), b""):
            h.update(chunk)
    return h.hexdigest()


def compute_content_hash(path: Path) -> str:
    """
    SHA256 del CONTENIDO sin la línea `package` y sin líneas vacías iniciales.
    Sirve para detectar archivos con el mismo cuerpo pero distinto package
    (típico cuando se hace fork con rebrand).
    """
    with open(path, "r", encoding="utf-8", errors="replace") as f:
        lines = f.readlines()
    filtered = []
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("package "):
            continue
        filtered.append(stripped)
    normalized = "\n".join(filtered)
    return hashlib.sha256(normalized.encode("utf-8")).hexdigest()


def collect_files_with_hashes(base: Path) -> dict:
    """Indexa archivos con ambos SHA: el del archivo y el del contenido (sin package)."""
    if not base.exists():
        return {}
    index = {}
    for path in base.rglob("*.java"):
        rel = str(path.relative_to(base))
        index[rel] = {
            "sha256": compute_sha256(path),
            "content_hash": compute_content_hash(path),
            "loc": sum(1 for _ in open(path, "r", encoding="utf-8", errors="replace")),
        }
    return index


def normalize_path(path: Path, base: Path) -> str:
    """Path relativo normalizado desde base."""
    try:
        return str(path.relative_to(base))
    except ValueError:
        return str(path)


def collect_organellium_files() -> list[dict]:
    """Recolecta todos los .java de Organellium (neoforge + api + engine + cytoplasm)."""
    files = []
    bases = [
        ("neoforge", ORGANELLIUM_SRC),
        ("api", ORGANELLIUM_API_SRC),
        ("engine", ORGANELLIUM_ENGINE_SRC),
        ("cytoplasm", CYTOPLASM_SRC),
    ]
    for module_name, base in bases:
        if not base.exists():
            continue
        for path in base.rglob("*.java"):
            rel = path.relative_to(base)
            files.append({
                "module": module_name,
                "rel_path": str(rel),
                "abs_path": str(path),
                "loc": sum(1 for _ in open(path, "r", encoding="utf-8", errors="replace")),
                "sha256": compute_sha256(path),
                "content_hash": compute_content_hash(path),
            })
    return files


def build_upstream_index(upstream_root: Path) -> dict[str, dict]:
    """
    Indexa todos los .java del upstream por path relativo + sha256 + content_hash.
    Devuelve dict {rel_path: {sha256, content_hash, loc}}.
    """
    return collect_files_with_hashes(upstream_root)


def classify_files(organellium_files: list[dict], upstream_index: dict[str, dict]) -> list[dict]:
    """Clasifica cada archivo de Organellium contra el upstream."""
    # Index upstream por content_hash para detectar renames/fork de packages
    upstream_content_hash_to_path = defaultdict(list)
    for rel, info in upstream_index.items():
        upstream_content_hash_to_path[info["content_hash"]].append(rel)

    for f in organellium_files:
        rel = f["rel_path"]
        sha = f["sha256"]
        content_hash = f["content_hash"]
        if rel not in upstream_index:
            # Archivo no existe en upstream (mismo path) — pero check por contenido
            if content_hash in upstream_content_hash_to_path:
                f["classification"] = "DELTA_RENAMED_FROM_UPSTREAM"
                f["upstream_original"] = upstream_content_hash_to_path[content_hash][0]
                f["upstream_match"] = None
                f["delta_lines"] = 0  # contenido idéntico, solo renombrado
            else:
                f["classification"] = "DELTA"
                f["upstream_match"] = None
                f["upstream_original"] = None
                f["delta_lines"] = f["loc"]
        elif upstream_index[rel]["sha256"] == sha:
            # Idéntico al upstream (mismo path) = UPSTREAM puro
            f["classification"] = "UPSTREAM"
            f["upstream_match"] = rel
            f["upstream_original"] = None
            f["delta_lines"] = 0
        elif upstream_index[rel]["content_hash"] == content_hash:
            # Mismo contenido (sin package), distinto path → rebrand/fork del package
            f["classification"] = "UPSTREAM_REBRANDED"
            f["upstream_match"] = rel
            f["upstream_original"] = None
            f["delta_lines"] = 0
        else:
            # Existe en upstream pero modificado = HYBRID
            f["classification"] = "HYBRID"
            f["upstream_match"] = rel
            f["upstream_original"] = None
            f["delta_lines"] = max(0, f["loc"] - upstream_index[rel]["loc"])

    return organellium_files


def analyze_mixins(organellium_files: list[dict]) -> dict:
    """Análisis específico de los mixins."""
    # Usar os.sep y check de substring mixin (sin confundir con mixed, mixing)
    sep = os.sep
    mixin_files = [f for f in organellium_files
                   if (sep + "mixin" + sep) in f["rel_path"]
                   or f["rel_path"].startswith("mixin" + sep)]
    classified = Counter(f["classification"] for f in mixin_files)
    delta_mixins = [f for f in mixin_files if f["classification"].startswith("DELTA")]
    upstream_mixins = [f for f in mixin_files if f["classification"] == "UPSTREAM"]
    hybrid_mixins = [f for f in mixin_files if f["classification"] == "HYBRID"]
    return {
        "total_mixins": len(mixin_files),
        "by_classification": dict(classified),
        "delta_mixins": len(delta_mixins),
        "upstream_mixins": len(upstream_mixins),
        "hybrid_mixins": len(hybrid_mixins),
        "delta_mixin_paths": [f["rel_path"] for f in delta_mixins],
        "hybrid_mixin_paths": [f["rel_path"] for f in hybrid_mixins],
    }


def write_json_report(files: list[dict], mixin_analysis: dict, output_path: Path, upstream_root: Path):
    """Escribe el JSON completo con todos los metadatos."""
    classification_counts = Counter(f["classification"] for f in files)
    by_module = defaultdict(Counter)
    for f in files:
        by_module[f["module"]][f["classification"]] += 1

    summary = {
        "generated_at": datetime.utcnow().isoformat() + "Z",
        "upstream_path": str(upstream_root),
        "upstream_indexed_files": "see upstream_index in body",
        "totals": {
            "total_files": len(files),
            "by_classification": dict(classification_counts),
            "by_module_classification": {m: dict(c) for m, c in by_module.items()},
            "total_loc": sum(f["loc"] for f in files),
            "delta_loc": sum(f.get("delta_lines", 0) for f in files),
        },
        "mixin_analysis": mixin_analysis,
        "files": files,
    }

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=2, sort_keys=True)
    print(f"[OK] JSON escrito: {output_path} ({output_path.stat().st_size} bytes)")


def write_text_report(files: list[dict], mixin_analysis: dict, output_path: Path, upstream_root: Path):
    """Escribe resumen legible para humanos."""
    classification_counts = Counter(f["classification"] for f in files)
    by_module = defaultdict(Counter)
    for f in files:
        by_module[f["module"]][f["classification"]] += 1

    total_loc = sum(f["loc"] for f in files)
    delta_loc = sum(f.get("delta_lines", 0) for f in files)

    lines = []
    lines.append("=" * 90)
    lines.append("AUDITORÍA ARQUITECTÓNICA — ORGANELLIUM vs EMBEDDIUM UPSTREAM")
    lines.append(f"Generado: {datetime.utcnow().isoformat()}Z")
    lines.append(f"Upstream: {upstream_root}")
    lines.append("=" * 90)
    lines.append("")

    lines.append("RESUMEN GLOBAL")
    lines.append("-" * 90)
    lines.append(f"Total archivos:    {len(files):5d}")
    lines.append(f"Total LOC:         {total_loc:6d}")
    lines.append(f"Delta LOC est.:    {delta_loc:6d}")
    lines.append("")
    lines.append("Clasificación:")
    for cls in ["DELTA", "DELTA_RENAMED_FROM_UPSTREAM", "UPSTREAM_REBRANDED", "HYBRID", "UPSTREAM"]:
        count = classification_counts.get(cls, 0)
        pct = 100.0 * count / len(files) if files else 0
        lines.append(f"  {cls:35s} {count:5d}  ({pct:5.1f}%)")
    lines.append("")

    lines.append("POR MÓDULO")
    lines.append("-" * 90)
    for module in sorted(by_module.keys()):
        counts = by_module[module]
        total = sum(counts.values())
        lines.append(f"{module:12s} ({total:3d} archivos):")
        for cls in ["DELTA", "DELTA_RENAMED_FROM_UPSTREAM", "UPSTREAM_REBRANDED", "HYBRID", "UPSTREAM"]:
            if counts.get(cls, 0) > 0:
                lines.append(f"    {cls:35s} {counts[cls]:3d}")
    lines.append("")

    lines.append("ANÁLISIS DE MIXINS")
    lines.append("-" * 90)
    m = mixin_analysis
    lines.append(f"Total mixins:        {m['total_mixins']:5d}")
    lines.append(f"  DELTA (nuestros):  {m['delta_mixins']:5d}")
    lines.append(f"  UPSTREAM:          {m['upstream_mixins']:5d}")
    lines.append(f"  HYBRID:            {m['hybrid_mixins']:5d}")
    lines.append("")
    if m["delta_mixins"] > 0:
        lines.append("Mixins DELTA (nuestros):")
        for p in m["delta_mixin_paths"]:
            lines.append(f"  {p}")
    lines.append("")

    lines.append("TOP 30 ARCHIVOS HYBRID POR LOC DELTA")
    lines.append("-" * 90)
    hybrids = sorted(
        [f for f in files if f["classification"] == "HYBRID"],
        key=lambda x: -x.get("delta_lines", 0),
    )[:30]
    for f in hybrids:
        lines.append(f"  [{f.get('delta_lines', 0):4d} delta LOC]  {f['rel_path']}")
    lines.append("")

    lines.append("ARCHIVOS DELTA POR MÓDULO (todos los nuestros)")
    lines.append("-" * 90)
    by_module_delta = defaultdict(list)
    for f in files:
        if f["classification"].startswith("DELTA"):
            by_module_delta[f["module"]].append(f)
    for module, flist in sorted(by_module_delta.items()):
        lines.append(f"{module} ({len(flist)} archivos):")
        for f in sorted(flist, key=lambda x: x["rel_path"]):
            lines.append(f"  [{f['loc']:4d} LOC]  {f['rel_path']}")
    lines.append("")

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with open(output_path, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"[OK] Reporte escrito: {output_path} ({output_path.stat().st_size} bytes)")


def main():
    parser = argparse.ArgumentParser(description="Auditoría arquitectónica Organellium vs Embeddium")
    parser.add_argument("--upstream", type=Path, default=DEFAULT_UPSTREAM_PATH,
                        help="Path al upstream Embeddium 1.0.15")
    parser.add_argument("--output", type=Path, default=PROJECT_ROOT / "build" / "audit.json",
                        help="Path del JSON de output")
    parser.add_argument("--report", type=Path, default=PROJECT_ROOT / "build" / "audit_report.txt",
                        help="Path del reporte legible")
    parser.add_argument("--no-report", action="store_true", help="Saltar reporte de texto")
    args = parser.parse_args()

    upstream_root = args.upstream.resolve()
    print(f"[INFO] Upstream: {upstream_root}")
    print(f"[INFO] ¿Existe?  {upstream_root.exists()}")

    if not upstream_root.exists():
        print(f"[WARN] Upstream no existe. Todos los archivos se marcan como DELTA (no se puede comparar).")
        print(f"[INFO] Para auditoría real, clona Embeddium 1.0.15 y pasa --upstream <path>")
        print(f"[INFO]   git clone --depth 1 --branch 1.0.15 https://github.com/FiniteReality/embeddium ../embeddium-upstream")

    print()
    print("[INFO] Indexando Organellium...")
    organellium_files = collect_organellium_files()
    print(f"[OK] {len(organellium_files)} archivos .java encontrados")

    print("[INFO] Indexando upstream...")
    upstream_index = build_upstream_index(upstream_root)
    print(f"[OK] {len(upstream_index)} archivos indexados en upstream")

    print("[INFO] Clasificando archivos...")
    organellium_files = classify_files(organellium_files, upstream_index)

    print("[INFO] Analizando mixins...")
    mixin_analysis = analyze_mixins(organellium_files)

    write_json_report(organellium_files, mixin_analysis, args.output, upstream_root)
    if not args.no_report:
        write_text_report(organellium_files, mixin_analysis, args.report, upstream_root)

    print()
    print("[DONE]")
    return 0


if __name__ == "__main__":
    sys.exit(main())