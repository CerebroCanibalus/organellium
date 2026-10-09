# [DELTA] Organellium (2026-10-08) - B0 de LUX-1.2b: diff de vertidos de PARIDAD a
# nivel CELDA (secciones "S <hex4096>" del modo detail de LightParityDumper).
#
# Uso:
#   python scripts/diff_light_detail.py a.txt b.txt
#   python scripts/diff_light_detail.py a.txt b.txt -1,-5        (solo ese chunk)
# Exit 0 = detalle identico; exit 1 = celdas distintas (lista las primeras).
#
# Decodificacion: DataLayer index = relY<<8 | relZ<<4 | relX; byte = index>>1
# (nibble bajo = index par); nibble = 0..15.
import sys


def parse_detail(path, only_chunk=None):
    """{(cx,cz,sectionY): {'fill': v} | {'hex': bytes}} solo de secciones no-null."""
    out = {}
    cur_chunk = None
    cur_section = None
    with open(path, "r", encoding="ascii", errors="replace") as f:
        for line in f:
            line = line.rstrip("\n")
            if line.startswith("# detail chunk "):
                rest = line[len("# detail chunk "):].strip()
                if rest.endswith(" NO-CARGADO"):
                    cur_chunk = None
                    continue
                cx, cz = (int(v) for v in rest.split(","))
                cur_chunk = (cx, cz)
                cur_section = None
            elif line.startswith("# section "):
                cur_section = int(line[len("# section "):])
            elif line.startswith("S ") and cur_chunk and cur_section is not None:
                if only_chunk and f"{cur_chunk[0]},{cur_chunk[1]}" != only_chunk:
                    cur_section = None
                    continue
                payload = line[2:]
                if payload == "null":
                    out[(cur_chunk[0], cur_chunk[1], cur_section)] = {"null": True}
                elif payload.startswith("fill "):
                    out[(cur_chunk[0], cur_chunk[1], cur_section)] = {"fill": int(payload[5:])}
                else:
                    out[(cur_chunk[0], cur_chunk[1], cur_section)] = {
                        "hex": bytes.fromhex(payload)}
    return out


def nibble(raw, index):
    b = raw[index >> 1]
    return (b >> 4) & 0xF if (index & 1) else b & 0xF


def section_value(sec, index):
    if sec.get("null"):
        return None
    if "fill" in sec:
        return sec["fill"]
    return nibble(sec["hex"], index)


def main():
    if len(sys.argv) not in (3, 4):
        sys.exit("uso: python scripts/diff_light_detail.py <a> <b> [chunk x,z]")
    only = sys.argv[3] if len(sys.argv) == 4 else None
    a = parse_detail(sys.argv[1], only)
    b = parse_detail(sys.argv[2], only)

    keys = sorted(set(a) & set(b))
    if not keys:
        print("[FAIL] sin secciones en comun (falta el modo detail en los dos vertidos?)")
        sys.exit(1)

    total_cells = 0
    diffs = []
    for key in keys:
        sa, sb_ = a[key], b[key]
        if sa == sb_:
            continue
        # recorrer celdas (solo si ambos tienen hex de igual largo)
        if "hex" in sa and "hex" in sb_ and len(sa["hex"]) == len(sb_["hex"]):
            for idx in range(2048):
                va = nibble(sa["hex"], idx)
                vb = nibble(sb_["hex"], idx)
                if va != vb:
                    total_cells += 1
                    if len(diffs) < 25:
                        y = idx >> 8
                        z = (idx >> 4) & 15
                        x = idx & 15
                        cx, cz, sy = key
                        diffs.append((cx * 16 + x, sy * 16 + y, cz * 16 + z, va, vb))
        else:
            diffs.append((key, "repr", str(sa)[:60], str(sb_)[:60]))
            total_cells += 1

    print(f"secciones comparadas={len(keys)} con diferencia de celda={total_cells}")
    for d in diffs:
        print("  ", d)
    if total_cells:
        sys.exit(1)
    print("[OK] detalle IDENTICO")


if __name__ == "__main__":
    main()
