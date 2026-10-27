#!/usr/bin/env python3
"""
audit_clean_markers.py — Limpia TODOS los marcadores // [DELTA]/[UPSTREAM aplicados.
Usar antes de reaplicar con formato corregido.
"""
import os
import re
import sys
from pathlib import Path

PROJECT_ROOT = Path(__file__).parent.parent.resolve()
BASES = [
    PROJECT_ROOT / "organellium-neoforge" / "src" / "main" / "java",
    PROJECT_ROOT / "organellium-api" / "src" / "main" / "java",
    PROJECT_ROOT / "organellium-engine" / "src" / "main" / "java",
    PROJECT_ROOT / "cytoplasm" / "src" / "main" / "java",
]

# Regex que matchea CUALQUIER marcador conocido (incluyendo el bug con em-dash)
MARKER_PATTERNS = [
    re.compile(r"// \[DELTA\].*\n"),
    re.compile(r"// \[UPSTREAM via rebrand\].*\n(?://.*\n)?"),
    re.compile(r"// \[UPSTREAM\].*\n"),
    re.compile(r"// \[HYBRID\].*\n"),
    re.compile(r"// \[UPSTREAM_REBRANDED\].*\n"),
    re.compile(r"// \[UNKNOWN\].*\n"),
]


def clean_file(path: Path, dry_run: bool = False) -> bool:
    """Limpia marcadores del archivo. Retorna True si modificó algo."""
    try:
        content = path.read_text(encoding="utf-8", errors="replace")
    except Exception:
        return False

    original = content
    for pattern in MARKER_PATTERNS:
        content = pattern.sub("", content)

    if content != original:
        if not dry_run:
            try:
                path.write_text(content, encoding="utf-8")
            except Exception as e:
                print(f"[WARN] No se pudo escribir {path}: {e}")
                return False
        return True
    return False


def main():
    dry_run = "--dry-run" in sys.argv
    if dry_run:
        print("[INFO] DRY-RUN: no se modificará nada")
    cleaned = 0
    for base in BASES:
        if not base.exists():
            continue
        for path in base.rglob("*.java"):
            if clean_file(path, dry_run):
                cleaned += 1
                if not dry_run:
                    print(f"  Cleaned: {path.relative_to(PROJECT_ROOT)}")
    print(f"[OK] {'Would clean' if dry_run else 'Cleaned'}: {cleaned} archivos")


if __name__ == "__main__":
    main()