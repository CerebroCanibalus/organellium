#!/usr/bin/env python3
"""
audit_apply_markers.py — FASE B MARCAJE

Aplica // [DELTA] o // [UPSTREAM via rebrand] al inicio de cada archivo .java
basado en la clasificación del audit_inventory.py.

Idempotente: si el archivo ya tiene marcador, no lo duplica.

Output:
- 574 archivos modificados con comentario al inicio
- Reporte: build/audit_markers_report.txt

Uso:
    python scripts/audit_apply_markers.py              # aplica todos
    python scripts/audit_apply_markers.py --dry-run   # solo muestra qué haría
    python scripts/audit_apply_markers.py --module neoforge   # solo un módulo
"""
import argparse
import json
import sys
from datetime import datetime
from pathlib import Path

PROJECT_ROOT = Path(__file__).parent.parent.resolve()


def load_audit(audit_path: Path) -> list[dict]:
    """Carga el JSON de auditoría."""
    if not audit_path.exists():
        print(f"[ERROR] No existe {audit_path}. Ejecuta primero audit_inventory.py")
        sys.exit(1)
    with open(audit_path, "r", encoding="utf-8") as f:
        data = json.load(f)
    return data["files"]


def make_marker(file_info: dict) -> str:
    """
    Construye el comentario de marcador para un archivo.
    IMPORTANTE:
    - ASCII puro (Java compila con encoding del sistema cp1252, no UTF-8).
    - Sin backslashes en paths (Java los interpreta como escapes: \\e = illegal).
    - Usar forward slashes en paths o escapar como \\\\
    """
    classification = file_info["classification"]
    module = file_info["module"]
    today = datetime.now().strftime("%Y-%m-%d")

    # Normalizar paths a forward slashes para evitar que Java interprete \\ como escape
    def safe_path(p: str) -> str:
        return p.replace("\\", "/") if p else p

    if classification == "DELTA":
        return f"// [DELTA] Organellium ({today}) - Module: {module}\n"
    elif classification == "DELTA_RENAMED_FROM_UPSTREAM":
        original = safe_path(file_info.get("upstream_original", "?"))
        return f"// [UPSTREAM via rebrand] ({today}) - Original: {original}\n// Organellium module: {module}\n"
    elif classification == "UPSTREAM":
        return f"// [UPSTREAM] ({today}) - Identical to upstream (unmodified)\n"
    elif classification == "HYBRID":
        delta_loc = file_info.get("delta_lines", 0)
        return f"// [HYBRID] ({today}) - Upstream modified, +{delta_loc} LOC delta - Module: {module}\n"
    elif classification == "UPSTREAM_REBRANDED":
        return f"// [UPSTREAM_REBRANDED] ({today}) - Same content, different package - Module: {module}\n"
    else:
        return f"// [UNKNOWN] ({today}) - Unknown classification: {classification}\n"


def already_has_marker(content: str) -> bool:
    """Chequea si el archivo ya tiene algún marcador [DELTA] o [UPSTREAM."""
    head = content[:500]
    return any(tag in head for tag in ["// [DELTA]", "// [UPSTREAM", "// [HYBRID]"])


def apply_marker(file_path: Path, marker: str, dry_run: bool = False) -> str:
    """
    Aplica el marcador al inicio del archivo.
    Retorna: 'applied' | 'already_present' | 'error'
    """
    if not file_path.exists():
        return "missing"
    try:
        content = file_path.read_text(encoding="utf-8", errors="replace")
    except Exception as e:
        print(f"[WARN] No se pudo leer {file_path}: {e}")
        return "error"

    if already_has_marker(content):
        return "already_present"

    new_content = marker + content
    if not dry_run:
        try:
            file_path.write_text(new_content, encoding="utf-8")
            return "applied"
        except Exception as e:
            print(f"[WARN] No se pudo escribir {file_path}: {e}")
            return "error"
    return "would_apply"


def main():
    parser = argparse.ArgumentParser(description="FASE B — Marcar archivos como DELTA/UPSTREAM")
    parser.add_argument("--audit", type=Path,
                        default=PROJECT_ROOT / "build" / "audit.json",
                        help="Path al JSON de auditoría")
    parser.add_argument("--dry-run", action="store_true",
                        help="Solo muestra qué archivos modificaría")
    parser.add_argument("--module", choices=["neoforge", "api", "engine", "cytoplasm", "all"],
                        default="all",
                        help="Procesa solo un módulo")
    parser.add_argument("--classification", choices=["DELTA", "DELTA_RENAMED_FROM_UPSTREAM", "all"],
                        default="all",
                        help="Procesa solo archivos de esta clasificación")
    parser.add_argument("--report", type=Path,
                        default=PROJECT_ROOT / "build" / "audit_markers_report.txt",
                        help="Path del reporte")
    args = parser.parse_args()

    files = load_audit(args.audit)
    print(f"[INFO] Cargados {len(files)} archivos del audit")

    # Filtrar
    if args.module != "all":
        files = [f for f in files if f["module"] == args.module]
        print(f"[INFO] Filtrado por módulo={args.module}: {len(files)} archivos")
    if args.classification != "all":
        files = [f for f in files if f["classification"] == args.classification]
        print(f"[INFO] Filtrado por clasificación={args.classification}: {len(files)} archivos")

    if args.dry_run:
        print("[INFO] DRY-RUN: no se modificará ningún archivo")

    # Aplicar marcadores
    results = {"applied": 0, "already_present": 0, "would_apply": 0, "error": 0, "missing": 0}
    modified = []
    for f in files:
        marker = make_marker(f)
        file_path = Path(f["abs_path"])
        if args.dry_run:
            content = file_path.read_text(encoding="utf-8", errors="replace") if file_path.exists() else ""
            if already_has_marker(content):
                results["already_present"] += 1
            else:
                results["would_apply"] += 1
                modified.append((f["rel_path"], marker.strip()))
        else:
            result = apply_marker(file_path, marker, dry_run=False)
            results[result] += 1
            if result == "applied":
                modified.append((f["rel_path"], marker.strip()))

    # Reporte
    report_lines = []
    report_lines.append("=" * 90)
    report_lines.append("FASE B — MARCAJE DE ARCHIVOS")
    report_lines.append(f"Generado: {datetime.now().isoformat()}")
    if args.dry_run:
        report_lines.append("MODO: DRY-RUN (no se modificó nada)")
    report_lines.append("=" * 90)
    report_lines.append("")
    report_lines.append("RESUMEN")
    report_lines.append("-" * 90)
    for k, v in results.items():
        report_lines.append(f"  {k:20s} {v}")
    report_lines.append("")

    if modified:
        report_lines.append("ARCHIVOS MARCADOS")
        report_lines.append("-" * 90)
        for rel, marker in modified[:100]:
            report_lines.append(f"  {marker}")
            report_lines.append(f"    → {rel}")
        if len(modified) > 100:
            report_lines.append(f"  ... y {len(modified) - 100} más")

    args.report.parent.mkdir(parents=True, exist_ok=True)
    with open(args.report, "w", encoding="utf-8") as f:
        f.write("\n".join(report_lines))
    print(f"[OK] Reporte: {args.report}")

    # Console summary
    print()
    print("RESUMEN:")
    for k, v in results.items():
        print(f"  {k:20s} {v}")
    if args.dry_run and results["would_apply"] > 0:
        print()
        print(f"[HINT] Ejecuta sin --dry-run para aplicar {results['would_apply']} marcadores")


if __name__ == "__main__":
    main()