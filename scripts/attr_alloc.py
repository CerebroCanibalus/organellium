# [DELTA] MEMORIA (2026-12-11) - QUE ALOCA EL FRAME QUE EL JFR ATRIBUYE A UN METODO.
#
# Uso: python scripts/attr_alloc.py <salida-de-jfr-print> <subcadena-del-frame> [TopN]
# Agrupa por (clase del objeto, PRIMER frame de la pila = sitio real de la allocacion) solo las
# muestras cuya pila contiene el frame pedido. Sin dependencias. (o_-)
import re
import sys
from collections import Counter

UNIDAD = {"bytes": 1, "kB": 1024, "MB": 1024 ** 2, "GB": 1024 ** 3}


def peso(texto):
    m = re.match(r"\s*([0-9.,]+)\s*([a-zA-Z]+)", texto)
    if not m:
        return 0
    return int(float(m.group(1).replace(",", "")) * UNIDAD.get(m.group(2), 1))


def main():
    ruta = sys.argv[1]
    aguja = sys.argv[2]
    top = int(sys.argv[3]) if len(sys.argv) > 3 else 12
    with open(ruta, encoding="utf-8", errors="replace") as f:
        lineas = f.read().splitlines()
    acum = Counter()
    i = 0
    n = len(lineas)
    while i < n:
        if lineas[i].strip() == "jdk.ObjectAllocationSample {":
            cls = "?"
            w = 0
            pila = []
            dentro = False
            i += 1
            while i < n and lineas[i].strip() != "}":
                l = lineas[i]
                if l.strip().startswith("objectClass = "):
                    cls = l.strip().split("objectClass = ")[1].split(" (")[0]
                elif l.strip().startswith("weight = "):
                    w = peso(l.strip().split("weight = ")[1])
                elif l.strip() == "stackTrace = [":
                    dentro = True
                elif dentro:
                    if l.strip() == "]":
                        dentro = False
                    else:
                        pila.append(l.strip())
                i += 1
            if any(aguja in fr for fr in pila):
                sitio = pila[0] if pila else "?"
                acum[(cls, sitio)] += w
        i += 1
    total = sum(acum.values())
    print("total atribuido (contiene el frame): %.1f MB" % (total / 1024 ** 2))
    for (cls, sitio), w in acum.most_common(top):
        print("%9.1f MB  %-28s %s" % (w / 1024 ** 2, cls, sitio))


main()
