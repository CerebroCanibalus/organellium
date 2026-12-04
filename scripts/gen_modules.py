#!/usr/bin/env python3
"""
gen_modules.py - R0 de docs/plans/reorganizacion-modulos.md

Regenera MODULES.md desde la VERDAD DEL ARBOL (marcadores + comparacion contra los
dos upstreams) y FLAGEA los marcadores que mienten.

Clasificacion por archivo .java:
  DELTA             marcador [DELTA]                      -> codigo propio
  UPSTREAM          marcador [UPSTREAM via rebrand] con   -> heredado; se compara
                    "Original: <path>"                       contra el upstream
  VENDOR_VOLCANIC   sin marcador bajo net/vulkanmod y el  -> vendor intocable.
                    path existe en volcanic-upstream         SIN marcador A PROPOSITO:
                                                             marcarlo rompe el diff
                                                             contra upstream.
  UNMARKED          sin marcador y no es vendor           -> BANDERA (regla 1 violada)

Banderas (exit 1 con --check):
  UNMARKED            archivo propio sin marcador
  UPSTREAM_DRIFTED    marcado UPSTREAM pero el contenido ya no coincide (lo tocamos)
  DELTA_IS_UPSTREAM   marcado DELTA pero es identico al upstream (deberia ser UPSTREAM)
  VENDOR_DRIFTED      vendor modificado sin [DELTA]
  ORIGINAL_MISSING    el "Original: <path>" no existe en el upstream declarado

Uso:
    python scripts/gen_modules.py              # escribe MODULES.md + reporte
    python scripts/gen_modules.py --dry-run    # solo imprime el resumen
    python scripts/gen_modules.py --check      # no escribe; exit 1 si hay banderas
    python scripts/gen_modules.py --upstream-embeddium <path> --upstream-volcanic <path>
"""

import argparse
import difflib
import os
import re
import sys
from collections import defaultdict
from datetime import date
from pathlib import Path

PROJECT_ROOT = Path(__file__).parent.parent.resolve()

DEFAULT_EMBEDDIUM = Path(r"<embeddium-upstream>-upstream\src\main\java")
DEFAULT_VOLCANIC = Path(r"<neoforge-workspace>\volcanic-upstream\src\main\java")

# (id, raiz de fuentes, rol) - el rol se mantiene a mano, es lo unico no derivable.
MODULES = [
    ("cytoplasm", "cytoplasm/src/main/java",
     "Libreria publica de infraestructura (scheduler, telemetria, compat, profiling). SIN Minecraft."),
    ("organellium-api", "organellium-api/src/main/java",
     "Contratos publicos (eventbus, render, vertex, options). NUNCA importa implementacion."),
    ("organellium-engine", "organellium-engine/src/main/java",
     "Motor de worldgen puro (scheduler, workers, luz). SIN Minecraft."),
    ("ferrumius", "ferrumius/src/main/java",
     "Nativo FFM (Java 21): compilador Rust de bytecode."),
    ("organellium-neoforge", "organellium-neoforge/src/main/java",
     "EL PRODUCTO: renderer unificado (cerebro + cuerpo Vulkan) + worldgen + glue sobre NeoForge 1.21.1."),
    ("vanilla-baseline", "vanilla-baseline/src/main/java",
     "Baseline Embeddium 1.0.15 para A/B. Solo test."),
]

RE_DELTA = re.compile(r"^\s*//\s*\[DELTA[^\]]*\]")
RE_UPSTREAM = re.compile(r"^\s*//\s*\[UPSTREAM via rebrand\][^\n]*?Original:\s*(\S+)")
RE_MODULE_TAG = re.compile(r"-\s*Module:\s*([A-Za-z0-9_-]+)")
RE_PACKAGE = re.compile(r"^\s*package\s+([\w.]+)\s*;", re.MULTILINE)

# Raices de paquete de nuestro codigo (lo que el rebrand renombro).
OUR_PKG_ROOTS = ("team.visceral.organellium", "team.visceral.cytoplasm")

HEADER_SCAN_LINES = 8

VENDOR_PREFIX = "net/vulkanmod"


def read_header(path: Path, n: int = HEADER_SCAN_LINES) -> str:
    """Primeras n lineas del archivo (donde vive el marcador)."""
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            return "".join(f.readline() for _ in range(n))
    except OSError:
        return ""


def normalized_code(path: Path, pkg_root_from: str = None, pkg_root_to: str = None) -> list:
    """
    Lineas significativas: sin comentarios, sin package/import, sin vacias.
    Opcionalmente reescribe la raiz de paquete (inverso del rebrand) para poder
    comparar contra el upstream.
    """
    out = []
    try:
        with open(path, "r", encoding="utf-8", errors="replace") as f:
            lines = f.read().splitlines()
    except OSError:
        return out
    for line in lines:
        s = line.strip()
        if not s or s.startswith("//") or s.startswith("package ") or s.startswith("import "):
            continue
        if pkg_root_from and pkg_root_to:
            s = s.replace(pkg_root_from, pkg_root_to)
        out.append(s)
    return out


def derive_upstream_pkg(original_rel: str) -> str:
    """De 'org/embeddedt/embeddium/impl/render/Foo.java' saca 'org.embeddedt.embeddium'."""
    parts = original_rel.split("/")[:-1]
    for i, p in enumerate(parts):
        if p in ("impl", "client", "api", "mixins", "mixin", "compat"):
            return ".".join(parts[:i])
    return ".".join(parts[:3])


def similarity(ours: list, theirs: list) -> float:
    if not ours and not theirs:
        return 1.0  # dos archivos vacios son identicos (Volcanic trae un archivo de 0 bytes)
    if not ours or not theirs:
        return 0.0
    return difflib.SequenceMatcher(None, ours, theirs, autojunk=False).ratio()


def index_java(root: Path) -> dict:
    """{rel_path: Path} de todos los .java bajo root. Claves SIEMPRE con '/'."""
    if not root.exists():
        return {}
    return {str(p.relative_to(root)).replace("\\", "/"): p for p in root.rglob("*.java")}


def area_of(rel: str) -> str:
    """Agrupa por area: net/vulkanmod/<sub> o team/visceral/organellium/<sub>."""
    rel = rel.replace("\\", "/")
    parts = rel.split("/")
    if parts[0] == "net" and len(parts) > 2:
        return "net/vulkanmod/" + parts[2] if len(parts) > 3 else "net/vulkanmod"
    if parts[:3] == ["team", "visceral", "organellium"]:
        if len(parts) > 3:
            return "team/visceral/organellium/" + parts[3]
        return "team/visceral/organellium"
    return "/".join(parts[:2]) if len(parts) > 1 else parts[0]


def classify_module(module_id: str, src_root: Path, volcanic_index: dict,
                    embeddium_index: dict) -> list:
    files = []
    for rel, path in sorted(index_java(src_root).items()):
        header = read_header(path)
        rec = {
            "module": module_id,
            "rel": rel,
            "area": area_of(rel),
            "abs": path,
            "kind": None,
            "flags": [],
            "note": "",
        }

        m_up = RE_UPSTREAM.search(header)
        m_de = RE_DELTA.search(header)
        m_tag = RE_MODULE_TAG.search(header)

        # el path debe coincidir con el paquete declarado: si no, el arbol miente.
        # (Paso real: el reemplazo de paquete toca el TEXTO de los archivos movidos a mano,
        #  no su ubicacion -> quedan tests con package 'worldgen' viviendo en 'impl/server'.)
        try:
            with open(path, "r", encoding="utf-8", errors="replace") as fh:
                body = fh.read(8192)
        except OSError:
            body = ""
        m_pkg = RE_PACKAGE.search(body)
        if m_pkg:
            expected = os.path.dirname(rel).replace("/", ".")
            if expected and m_pkg.group(1) != expected:
                rec["flags"].append("PKG_PATH_MISMATCH")
                rec["note"] = "declara '%s' pero vive en '%s'" % (m_pkg.group(1), expected)

        if m_up:
            original = m_up.group(1)
            rec["kind"] = "UPSTREAM"
            rec["original"] = original
            # el original vive en embeddium o en volcanic segun la raiz del path
            up_index, up_name = (volcanic_index, "volcanic") \
                if original.startswith(VENDOR_PREFIX) else (embeddium_index, "embeddium")
            rec["upstream"] = up_name
            up_path = up_index.get(original)
            if up_path is None:
                rec["flags"].append("ORIGINAL_MISSING")
                rec["note"] = "Original: %s no existe en %s" % (original, up_name)
            else:
                pkg_to = derive_upstream_pkg(original)
                ours = normalized_code(path, OUR_PKG_ROOTS[0], pkg_to)
                theirs = normalized_code(up_path)
                rec["ratio"] = similarity(ours, theirs)
                if rec["ratio"] < 0.90:
                    rec["flags"].append("UPSTREAM_DRIFTED")
                    rec["note"] = "ratio %.3f vs %s (lo tocamos y el marcador miente)" % (
                        rec["ratio"], up_name)
        elif m_de:
            rec["kind"] = "DELTA"
            rec["tag"] = m_tag.group(1) if m_tag else None
            # si el path existe en un upstream y el contenido es IDENTICO, el marcador miente.
            # OJO (2026-10-22): antes era `ratio >= 0.99`, que marcaba como "identico" un archivo con
            # un delta chico (2-3 lineas en 400) => un vendor con un `[DELTA]` real y minimo era
            # imposible de representar: o bandera por DELTA, o drift escondido por VENDOR. Ahora la
            # comparacion es EXACTA (`normalized_code` ya quita comentarios/vacias/import) y el otro
            # lado (`VENDOR_DRIFTED`) se volvio igual de exacto => ningun hueco. (o_O)
            for up_name, up_index in (("volcanic", volcanic_index), ("embeddium", embeddium_index)):
                up_path = up_index.get(rel)
                if up_path is None:
                    continue
                ours = normalized_code(path, OUR_PKG_ROOTS[0], derive_upstream_pkg(rel))
                ratio = similarity(ours, normalized_code(up_path))
                if ratio >= 1.0:
                    rec["flags"].append("DELTA_IS_UPSTREAM")
                    rec["note"] = "identico a %s (%s)" % (up_name, rel)
                    break
        else:
            if rel.startswith(VENDOR_PREFIX):
                rec["kind"] = "VENDOR_VOLCANIC"
                up_path = volcanic_index.get(rel)
                if up_path is None:
                    rec["flags"].append("UNMARKED")
                    rec["note"] = "bajo el vendor pero no existe en volcanic-upstream: archivo nuestro sin marcar"
                else:
                    ours = normalized_code(path)
                    ratio = similarity(ours, normalized_code(up_path))
                    rec["ratio"] = ratio
                    # exacto: cualquier diferencia de CODIGO sin `[DELTA]` es drift (antes `< 0.99`
                    # dejaba pasar ediciones chicas sin marcador). (o_O)
                    if ratio < 1.0:
                        rec["flags"].append("VENDOR_DRIFTED")
                        rec["note"] = "vendor modificado (ratio %.3f) sin [DELTA]" % ratio
            else:
                rec["kind"] = "UNMARKED"
                rec["flags"].append("UNMARKED")
                rec["note"] = "sin marcador y no es vendor (regla 1)"
        files.append(rec)
    return files


def build_report(all_files: list, embeddium: Path, volcanic: Path) -> str:
    lines = []
    lines.append("gen_modules.py - reporte de provenance")
    lines.append("fecha: %s" % date.today().isoformat())
    lines.append("upstream embeddium: %s (%s)" % (embeddium, "OK" if embeddium.exists() else "FALTA"))
    lines.append("upstream volcanic:  %s (%s)" % (volcanic, "OK" if volcanic.exists() else "FALTA"))
    lines.append("")

    by_kind = defaultdict(int)
    for f in all_files:
        by_kind[f["kind"]] += 1
    lines.append("=== por clase ===")
    for k in sorted(by_kind):
        lines.append("  %-16s %5d" % (k, by_kind[k]))
    lines.append("")

    by_area = defaultdict(lambda: defaultdict(int))
    for f in all_files:
        by_area[f["area"]][f["kind"]] += 1
    lines.append("=== por area (neoforge) ===")
    for area in sorted(by_area):
        a = by_area[area]
        lines.append("  %-46s total=%4d  %s" % (
            area, sum(a.values()),
            "  ".join("%s=%d" % (k, a[k]) for k in sorted(a))))
    lines.append("")

    flagged = [f for f in all_files if f["flags"]]
    lines.append("=== BANDERAS (%d) ===" % len(flagged))
    for f in flagged:
        lines.append("  [%s] %s" % (",".join(f["flags"]), f["rel"]))
        if f["note"]:
            lines.append("        %s" % f["note"])
    lines.append("")

    drifted = [f for f in all_files if f["kind"] == "UPSTREAM" and "ratio" in f]
    if drifted:
        drifted.sort(key=lambda f: f["ratio"])
        lines.append("=== UPSTREAM con menor similitud (top 25) ===")
        for f in drifted[:25]:
            lines.append("  %.3f  %s" % (f["ratio"], f["rel"]))
        lines.append("")
    return "\n".join(lines)


def build_modules_md(all_files: list, embeddium: Path, volcanic: Path) -> str:
    today = date.today().isoformat()
    by_module = defaultdict(list)
    for f in all_files:
        by_module[f["module"]].append(f)

    out = []
    out.append("# MODULES.md - Registro de verdad de Organellium")
    out.append("")
    out.append("> **GENERADO por `scripts/gen_modules.py` el %s. NO editar a mano: editar el script.**" % today)
    out.append("> Regenerar: `python scripts/gen_modules.py`. Verificar (exit 1 si hay banderas):")
    out.append("> `python scripts/gen_modules.py --check`.")
    out.append(">")
    out.append("> **Regla de oro:** lo que NO esta marcado `[DELTA]` es **upstream**. Hay DOS upstreams:")
    out.append("> - **Embeddium 1.0.15** (`%s`) -> origen de `team/visceral/**` (rebrand)." % embeddium)
    out.append("> - **Volcanic** (`%s`) -> origen de `net/vulkanmod/**` (LGPL-3.0, ver `NOTICE`)." % volcanic)
    out.append(">")
    out.append("> No se toca codigo upstream sin `[DELTA]` + diff previo contra su upstream.")
    out.append("")

    out.append("## 1. Modulos")
    out.append("")
    out.append("| Modulo | Rol | .java | DELTA | UPSTREAM | vendor | sin marcar |")
    out.append("|---|---|---:|---:|---:|---:|---:|")
    for mod_id, _src, rol in MODULES:
        fs = by_module.get(mod_id, [])
        if not fs:
            continue
        c = defaultdict(int)
        for f in fs:
            c[f["kind"]] += 1
        out.append("| `:%s` | %s | %d | %d | %d | %d | %d |" % (
            mod_id, rol, len(fs),
            c.get("DELTA", 0), c.get("UPSTREAM", 0),
            c.get("VENDOR_VOLCANIC", 0), c.get("UNMARKED", 0)))
    out.append("")

    out.append("## 2. Provenance por area (`:organellium-neoforge`)")
    out.append("")
    out.append("| Area | .java | `[DELTA]` | `[UPSTREAM]` | vendor | sin marcar |")
    out.append("|---|---:|---:|---:|---:|---:|")
    by_area = defaultdict(list)
    for f in by_module.get("organellium-neoforge", []):
        by_area[f["area"]].append(f)
    for area in sorted(by_area):
        fs = by_area[area]
        c = defaultdict(int)
        for f in fs:
            c[f["kind"]] += 1
        out.append("| `%s` | %d | %d | %d | %d | %d |" % (
            area, len(fs), c.get("DELTA", 0), c.get("UPSTREAM", 0),
            c.get("VENDOR_VOLCANIC", 0), c.get("UNMARKED", 0)))
    out.append("")

    flagged = [f for f in all_files if f["flags"]]
    out.append("## 3. Salud de los marcadores")
    out.append("")
    if not flagged:
        out.append("**Sin banderas.** Cada archivo declara su provenance y el marcador coincide")
        out.append("con el arbol. Los `net/vulkanmod/**` sin marcar son el vendor Volcanic: es")
        out.append("intencional (marcarlos romperia el diff contra `volcanic-upstream`).")
    else:
        out.append("**%d archivos con bandera** (detalle en `build/modules_report.txt`):" % len(flagged))
        out.append("")
        out.append("| Bandera | Archivo | Nota |")
        out.append("|---|---|---|")
        for f in flagged:
            out.append("| `%s` | `%s` | %s |" % (",".join(f["flags"]), f["rel"], f["note"]))
    out.append("")

    out.append("## 4. Excepciones declaradas")
    out.append("")
    out.append("1. **`net/vulkanmod/**` no lleva marcador.** Es el vendor Volcanic, diffado contra")
    out.append("   `volcanic-upstream` por path. Agregarle una linea de comentario cambiaria los 544")
    out.append("   archivos y mataria el diff. Se aisla, no se marca ni se renombra.")
    out.append("2. **Nuestros deltas DENTRO del vendor** (9 archivos) SI llevan `[DELTA]`.")
    out.append("3. **`run/` y `test-server/`** no entran: son datos de usuario.")
    out.append("")
    return "\n".join(out)


def main() -> int:
    ap = argparse.ArgumentParser(description="Regenera MODULES.md desde la verdad del arbol.")
    ap.add_argument("--dry-run", action="store_true", help="no escribe nada, solo imprime")
    ap.add_argument("--check", action="store_true", help="exit 1 si hay banderas; no escribe")
    ap.add_argument("--upstream-embeddium", default=str(DEFAULT_EMBEDDIUM))
    ap.add_argument("--upstream-volcanic", default=str(DEFAULT_VOLCANIC))
    args = ap.parse_args()

    embeddium = Path(args.upstream_embeddium)
    volcanic = Path(args.upstream_volcanic)

    emb_index = index_java(embeddium)
    vol_index = index_java(volcanic)
    print("[gen_modules] embeddium: %d .java  |  volcanic: %d .java" % (
        len(emb_index), len(vol_index)))
    if not emb_index:
        print("[gen_modules] AVISO: upstream embeddium vacio -> la comparacion sera ciega")
    if not vol_index:
        print("[gen_modules] AVISO: upstream volcanic vacio -> la comparacion sera ciega")

    all_files = []
    for mod_id, src_rel, _rol in MODULES:
        src_root = PROJECT_ROOT / src_rel
        if not src_root.exists():
            continue
        all_files.extend(classify_module(mod_id, src_root, vol_index, emb_index))

    report = build_report(all_files, embeddium, volcanic)
    flagged = [f for f in all_files if f["flags"]]

    if args.dry_run or args.check:
        print(report)
        if args.check and flagged:
            print("[gen_modules] FAIL: %d archivos con bandera" % len(flagged))
            return 1
        if args.check:
            print("[gen_modules] OK: sin banderas")
        return 0

    # [DELTA] 2026-12-04 (REGLA: SOLO DOCS PUBLICAS): MODULES.md es interno -> _privado/ (ignorado).
    privado = PROJECT_ROOT / "_privado"
    privado.mkdir(exist_ok=True)
    (privado / "MODULES.md").write_text(build_modules_md(all_files, embeddium, volcanic),
                                        encoding="utf-8")
    report_dir = PROJECT_ROOT / "build"
    report_dir.mkdir(exist_ok=True)
    (report_dir / "modules_report.txt").write_text(report, encoding="utf-8")
    print("[gen_modules] MODULES.md regenerado (%d archivos, %d banderas)" % (
        len(all_files), len(flagged)))
    print("[gen_modules] reporte: build/modules_report.txt")
    if flagged:
        print("[gen_modules] BANDERAS:")
        for f in flagged:
            print("  [%s] %s -- %s" % (",".join(f["flags"]), f["rel"], f["note"]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
