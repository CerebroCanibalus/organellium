# [DELTA] Organellium (2026-10-08) - Comparador LUX-0 de paridad de luz.
#
# Compara dos vertidos de LightParityDumper (formato: lineas "x,z=sky=HEX,block=HEX"
# o "x,z=U" para chunk no cargado) y evaluya IDENTIDAD bit-a-bit sobre la INTERSECCION
# (el pregen con purge descarga atras del frente -> el set cargado puede tener jitter
# de timing entre corridas; solo-A/solo-B se reporta como WARN, no como fallo).
#
# Uso:
#   python scripts/compare_light_parity.py build/light-parity-a.txt build/light-parity-b.txt
# Exit 0 = luz identica en la interseccion; exit 1 = MISMATCH (se listan los primeros).
import sys


def load(path):
    rows = {}
    global_digest = None
    with open(path, "r", encoding="ascii", errors="replace") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line or line.startswith("#"):
                if line.startswith("# global="):
                    global_digest = line.split("=", 1)[1].strip()
                continue
            if line.startswith("S "):  # detalle de celdas (B0): no es fila de parity
                continue
            key, _, val = line.partition("=")
            rows[key] = val
    return rows, global_digest


def main():
    if len(sys.argv) != 3:
        sys.exit("uso: python scripts/compare_light_parity.py <a.txt> <b.txt>")
    a, ga = load(sys.argv[1])
    b, gb = load(sys.argv[2])

    common = set(a) & set(b)
    only_a = set(a) - set(b)
    only_b = set(b) - set(a)

    mismatches = []
    for key in sorted(common):
        if a[key] != b[key]:
            mismatches.append((key, a[key], b[key]))

    print(f"A={sys.argv[1]} chunks={len(a)} global={ga}")
    print(f"B={sys.argv[2]} chunks={len(b)} global={gb}")
    print(f"comun={len(common)} soloA={len(only_a)} soloB={len(only_b)} "
          f"mismatch={len(mismatches)}")

    if only_a or only_b:
        print(f"[WARN] jitter de conjunto (esperado con purge): soloA={len(only_a)} "
              f"soloB={len(only_b)} - evaluar solo la interseccion")
        for key in sorted(list(only_a))[:3]:
            print(f"  soloA: {key} = {a[key]}")
        for key in sorted(list(only_b))[:3]:
            print(f"  soloB: {key} = {b[key]}")

    if mismatches:
        print("[FAIL] LUZ DIFERENTE en la interseccion:")
        for key, va, vb in mismatches[:10]:
            print(f"  {key}: A={va} B={vb}")
        if len(mismatches) > 10:
            print(f"  ... y {len(mismatches) - 10} mas")
        sys.exit(1)

    if not common:
        print("[FAIL] interseccion vacia: nada que comparar (corridas invalidas?)")
        sys.exit(1)
    print("[OK] luz IDENTICA en la interseccion")


if __name__ == "__main__":
    main()
