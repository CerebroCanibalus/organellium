# [DELTA] MEMORIA (2026-12-10) - QUE CLASE, QUE HILO Y QUE CODIGO SE LLEVAN LA MEMORIA DE UN .jfr.
#
# POR QUE EXISTE: el medidor `[ram]` dice CUANTO hay y QUE HILO aloca; no dice QUE objeto es.
# El JFR si, con dos muestreos que responden preguntas OPUESTAS y no se pueden mezclar:
#   - jdk.ObjectAllocationSample -> CHURN: todo lo que se aloca (se muera o no). Su `weight` es el
#     tamano estimado del total muestreado, asi que la suma es una ESTIMACION de bytes alocados.
#   - jdk.OldObjectSample        -> RETENIDO: solo lo que sobrevivio al GC. Trae `objectSize` por
#     objeto (sin peso estadistico): sirve para RANKEAR, no para estimar el heap entero.
# Cortes de cada uno: por CLASE, por HILO y por PRIMER FRAME (el primero no-JDK, y el primero NUESTRO).
# Uso: python scripts/jfr_alloc.py <archivo.jfr> [TopN]
# Sin dependencias: delega en `jfr print` del JDK y agrega aqui. (o_-)
import os
import re
import subprocess
import sys
from collections import Counter

UNIDAD = {"bytes": 1, "kB": 1024, "MB": 1024 ** 2, "GB": 1024 ** 3}
JDK_PREFIJO = re.compile(r"(java|javax|jdk|sun|com\.sun)\.")


def java_home_bin():
    jh = os.environ.get("JAVA_HOME", "")
    cand = os.path.join(jh, "bin", "jfr.exe" if os.name == "nt" else "jfr")
    return cand if os.path.exists(cand) else "jfr"


def peso(texto):
    m = re.match(r"\s*([0-9.]+)\s*([a-zA-Z]+)", texto)
    if not m:
        return 0
    return int(float(m.group(1)) * UNIDAD.get(m.group(2), 1))


def clase_de_descripcion(desc):
    # "byte[1552227]" -> "byte[]"; "java.lang.String ..." -> "java.lang.String"
    m = re.match(r"([\w.$]+)\[(\d+)\]", desc)
    return m.group(1) + "[]" if m else (desc.split()[0] if desc else "?")


def leer(jfr_file, evento):
    out = subprocess.run([java_home_bin(), "print", "--events", evento,
                          "--stack-depth", "24", jfr_file],
                         capture_output=True, text=True, errors="replace", timeout=1800)
    if out.returncode != 0:
        print("jfr print fallo:", (out.stderr or "")[:500])
        return None
    return out.stdout


def agregar(texto, evento, campo_tam, con_descripcion, topn):
    por_clase, por_hilo, por_frame, por_no_jdk = Counter(), Counter(), Counter(), Counter()
    total = 0
    n = 0
    obj = hilo = None
    w = 0
    pila = []
    en_pila = False

    def cerrar():
        nonlocal total, n, obj, hilo, w, pila
        if obj is None:
            return
        n += 1
        total += w
        por_clase[obj] += w
        por_hilo[hilo] += w
        propio = next((f for f in pila if "team.visceral" in f), None)
        if propio:
            por_frame[propio.strip()] += w
        ajeno = next((f for f in pila if not JDK_PREFIJO.match(f.strip())), None)
        if ajeno:
            por_no_jdk[ajeno.strip()] += w
        obj, hilo, w, pila = None, None, 0, []

    for linea in texto.splitlines():
        s = linea.strip()
        if s.startswith(evento + " {"):
            cerrar()
            continue
        if s == "}":
            cerrar()
            continue
        if s.startswith("objectClass ="):
            obj = s.split("=", 1)[1].split(" (classLoader")[0].strip()
        elif con_descripcion and s.startswith("object ="):
            obj = clase_de_descripcion(s.split("=", 1)[1].strip().strip("[]").strip())
        elif s.startswith(campo_tam + " ="):
            w = peso(s.split("=", 1)[1])
        elif s.startswith("eventThread ="):
            hilo = s.split("=", 1)[1].split(" (javaThreadId")[0].strip().strip('"')
        elif s.startswith("stackTrace = ["):
            en_pila = True
        elif en_pila and s == "]":
            en_pila = False
        elif en_pila:
            pila.append(s)
    cerrar()

    print("[jfr] %s | eventos=%d | total=%s" % (evento, n, mb(total)))
    for titulo, c in (("CLASE", por_clase), ("HILO", por_hilo),
                     ("PRIMER FRAME NO-JDK", por_no_jdk), ("PRIMER FRAME NUESTRO", por_frame)):
        print("[jfr]   por %s:" % titulo)
        for k, v in c.most_common(topn):
            print("    %10s  %s" % (mb(v), k))


def mb(b):
    return "%.1f MB" % (b / (1024.0 * 1024.0))


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    jfr_file = sys.argv[1]
    topn = int(sys.argv[2]) if len(sys.argv) > 2 else 10

    texto = leer(jfr_file, "jdk.ObjectAllocationSample")
    if texto is not None:
        agregar(texto, "jdk.ObjectAllocationSample", "weight", False, topn)
    texto = leer(jfr_file, "jdk.OldObjectSample")
    if texto is not None:
        agregar(texto, "jdk.OldObjectSample", "objectSize", True, topn)
    return 0


if __name__ == "__main__":
    sys.exit(main())
