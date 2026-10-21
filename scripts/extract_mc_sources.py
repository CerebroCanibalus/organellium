#!/usr/bin/env python3
"""Extrae las fuentes de vanilla (NeoForm) que el fill necesita como VERDAD.

POR QUE: el kernel K1 (el upsample del fill en la GPU) tiene que replicar el
algoritmo de vanilla BIT A BIT (el `Mth.lerp3` de `NoiseChunk`). Escribirlo de
memoria es exactamente el error que el proyecto ya pago ("el baseline del A/B
es vanilla puro y no una reimplementacion nuestra"). Este script deja las
fuentes en `build/_mc_src/` para poder citarlas (y para los tests).

USO:  python scripts/extract_mc_sources.py [archivo.java ...]

Si no se pasan archivos, extrae la lista por defecto (los que necesita el fill).
"""
import glob
import os
import sys
import zipfile

DEFAULT_FILES = [
    "net/minecraft/world/level/levelgen/NoiseChunk.java",
    "net/minecraft/util/Mth.java",
    "net/minecraft/world/level/levelgen/Aquifer.java",
    "net/minecraft/world/level/levelgen/NoiseBasedAquifer.java",
    "net/minecraft/world/level/levelgen/NoiseBasedChunkGenerator.java",
    "net/minecraft/world/level/levelgen/ChunkGenerator.java",
]

OUT_DIR = os.path.join("build", "_mc_src")


def find_jar():
    """El jar de NeoForm con las fuentes de MC (el que el build usa)."""
    pattern = os.path.join(
        os.path.expanduser("~"), ".gradle", "caches", "neoformruntime",
        "intermediate_results", "sourcesAndCompiledWithNeoForge_*_output.jar")
    cands = sorted(glob.glob(pattern))
    if not cands:
        return None
    # El mas grande suele ser el de la version mas nueva; da igual: la geometria
    # del lattice y el lerp3 son iguales en 1.21.x. Se toma el primero que
    # contenga el archivo pedido.
    return cands


def main():
    files = sys.argv[1:] or DEFAULT_FILES
    jars = find_jar()
    if not jars:
        print("[FAIL] no encontre el jar de NeoForm (sourcesAndCompiledWithNeoForge_*_output.jar)")
        return 1
    os.makedirs(OUT_DIR, exist_ok=True)
    missing = []
    for target in files:
        done = False
        for jar in jars:
            try:
                z = zipfile.ZipFile(jar)
            except Exception:
                continue
            if target in z.namelist():
                data = z.read(target).decode("utf-8", "replace")
                out = os.path.join(OUT_DIR, os.path.basename(target))
                with open(out, "w", encoding="utf-8", newline="") as fh:
                    fh.write(data)
                print(f"[OK] {target} -> {out} ({len(data)} bytes)")
                done = True
                break
        if not done:
            missing.append(target)
    if missing:
        print("[WARN] no encontrados: " + ", ".join(missing))
    return 0


if __name__ == "__main__":
    sys.exit(main())
