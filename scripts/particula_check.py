# -*- coding: utf-8 -*-
"""[DELTA] R3-particulas (2026-11-30) LA PUERTA DE LA PARTICULA: SE APAGA COMO EL SUELO.

QUE MIDE: el ultimo cabo de R3. `particle.vsh` leia SOLO el lightmap de vanilla
(`vertexColor = Color * texelFetch(Sampler2, UV2/16, 0)`), asi que una particula en una zona oscura con
el preset `extrema` seguia brillando mientras el suelo ya estaba a negro.

COMO SE MIDE: dos corridas del MISMO mundo (fresco en cada brazo), la MISMA camara y el MISMO sha,
cambiando solo el preset (`vanilla` contra `extrema`). En una ventana alrededor de la rafaga:

    k = p95(luma_extrema) / p95(luma_vanilla)

Por que el PERCENTIL 95 y no la mediana: la rafaga cubre la mayor parte de la ventana, pero no toda, y el
fondo de esa esquina es oscuro en LOS DOS brazos. La mediana se deja arrastrar por el fondo; el p95 cae
dentro de las particulas. El color de la particula es un parametro del comando (`dust` BLANCO, 1,1,1), o
sea que el pixel mide la LUZ y no la textura; y `speed 0` la deja quieta, para que la medida no dependa
de su animacion.

LAS PUERTAS:
  1. HAY ALGO QUE MEDIR: p95 de vanilla >= 10. Si el grupo no esta (o cae fuera de cuadro) el
     verificador dice SIN MEDIDA y no da veredicto. OJO con el valor absoluto: en la esquina elegida la
     luz de BLOQUE de vanilla es CERO (su propagacion es Manhattan, la nuestra euclidea) y lo que
     ilumina la particula en el preset `vanilla` es el suelo de gris del lightmap (0,0995). Medido:
     p95 ~14. En `extrema` ese termino es el que se hunde (`noche` * `gamma`), y por eso el cociente es
     grande incluso con niveles bajos.
  2. LA PARTICULA SE APAGA: k <= 0.50. ANTES de este cambio valia 1,000 EXACTO (el shader no tenia ni el
     campo ni el bloque de oscuridad): es la senal que separa "R3-particulas funciona" de "no esta".
  3. CONTROL DURO: la PARED del fondo (TERRENO, la ley de D0) se hunde con k <= 0.80. Si no, la perilla
     no entro en esta sala y el cociente de la particula no diria nada.

OJO con `flame`: su `getLightColor` SUMA hasta 15 niveles con la edad (`FlameParticle:37-40`), asi que a
media vida es full-bright y el cociente saldria 1,0 en los dos brazos. Por eso la escena usa `dust`.

ASCII puro. (o_-)
"""

import json
import os
import re
import sys

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import estres_check as E          # base_camara / proyectar / ALTO_OJO: la MISMA geometria (o_-)

K_PARTICULA_MAX = 0.50   # la particula TIENE que apagarse (antes de R3-particulas vale 1,000)
K_PARED_MAX = 0.80       # control duro: la pared del fondo (terreno) se hunde de verdad
P95_MIN_VANILLA = 10.0   # por debajo de esto no hay grupo que medir (o esta fuera de cuadro)


def luma(img):
    return 0.2126 * img[:, :, 0] + 0.7152 * img[:, :, 1] + 0.0722 * img[:, :, 2]


def leer_png(carpeta, nombre):
    ruta = os.path.join(carpeta, "screenshots", nombre + ".png")
    if not os.path.exists(ruta):
        return None
    return np.asarray(Image.open(ruta).convert("RGB"), dtype=np.float64)


def recorte(L, px, py, radio):
    """El recorte cuadrado de la ventana, o None si cae fuera. (o_-)"""
    alto, ancho = L.shape[0], L.shape[1]
    x0 = max(0, int(round(px)) - radio)
    x1 = min(ancho, int(round(px)) + radio + 1)
    y0 = max(0, int(round(py)) - radio)
    y1 = min(alto, int(round(py)) + radio + 1)
    if x1 <= x0 or y1 <= y0:
        return None
    return L[y0:y1, x0:x1]


def sondas_del_log(carpeta):
    """El nivel de la sonda de la rafaga, si el log esta al lado. (o_-)"""
    tag = os.path.basename(carpeta.rstrip("/\\"))
    log = os.path.join(os.path.dirname(os.path.dirname(carpeta.rstrip("/\\"))), tag + ".log")
    if not os.path.exists(log):
        return None
    patron = re.compile(r"\[sonda fija\] n=\d+ \((-?\d+),(-?\d+),(-?\d+)\).*?nivel=(-?\d+)")
    for linea in open(log, encoding="utf-8", errors="replace"):
        m = patron.search(linea)
        if m:
            return "%s = nivel %s" % ((m.group(1), m.group(2), m.group(3)), m.group(4))
    return None


def main():
    args = [a for a in sys.argv[1:]]
    control = None
    if "--control" in args:
        i = args.index("--control")
        control = [int(v) for v in args[i + 1:i + 5]]
        del args[i:i + 5]
    if len(args) < 2:
        print("uso: python scripts/particula_check.py <carpeta-vanilla> <carpeta-extrema>"
              " [--control x y ancho alto]")
        return 2
    a = args[0].rstrip("/\\")
    b = args[1].rstrip("/\\")

    ruta_esc = os.path.join(a, "escena.json")
    if not os.path.exists(ruta_esc):
        ruta_esc = os.path.join(b, "escena.json")
    if not os.path.exists(ruta_esc):
        print("no encuentro escena.json en ninguna de las dos carpetas (se corrio con -Escena particula?)")
        return 2
    with open(ruta_esc, "r", encoding="utf-8") as fh:
        esc = json.load(fh)

    vista = None
    for v in esc.get("vistas", []):
        if v.get("nombre") == "particula":
            vista = v
            break
    if vista is None:
        print("escena.json no trae la vista `particula`: esta carpeta no es de la escena particula")
        return 2
    fov = float(esc.get("fov", 70.0))
    ancho = int(esc.get("foto", 1920))
    alto = int(esc.get("fila", 1080))

    img_a = leer_png(a, "particula")
    img_b = leer_png(b, "particula")
    if img_a is None or img_b is None:
        print("FALTA la foto `particula.png` en %s" % ("vanilla" if img_a is None else "extrema"))
        return 2
    if img_a.shape != img_b.shape:
        print("las dos fotos no miden lo mismo: %s vs %s" % (img_a.shape, img_b.shape))
        return 2

    La, Lb = luma(img_a), luma(img_b)
    f, der, arriba = E.base_camara(vista, vista["yaw"])
    ojo = np.array([vista["x"], vista["y"] + E.ALTO_OJO, vista["z"]], dtype=np.float64)

    print("vanilla : %s" % a)
    print("extrema : %s" % b)
    print("cociente k = p95(extrema) / p95(vanilla) sobre la ventana de la rafaga")
    sonda = sondas_del_log(a)
    if sonda:
        print("sonda del campo en la rafaga: %s" % sonda)
    print()

    m = None
    for cand in esc.get("medidas", []):
        if cand.get("nombre") == "rafaga":
            m = cand
            break
    if m is None:
        print("escena.json no trae la medida `rafaga`")
        return 2
    px, py, dist = E.proyectar(np.array([m["x"], m["y"], m["z"]], dtype=np.float64), ojo,
                               f, der, arriba, fov, ancho, alto)
    if px is None:
        print("la rafaga queda FUERA DE CUADRO: el montaje no es el que se cree")
        return 3
    radio = int(m.get("radio", 60))
    ca = recorte(La, px, py, radio)
    cb = recorte(Lb, px, py, radio)
    if ca is None or cb is None:
        print("la ventana de la rafaga cae fuera de la foto")
        return 3

    p95_a = float(np.percentile(ca, 95))
    p95_b = float(np.percentile(cb, 95))
    p50_a = float(np.median(ca))
    p50_b = float(np.median(cb))
    k = (p95_b / p95_a) if p95_a > 1.0 else float("nan")
    print("  %-8s %9s %9s %8s %s" % ("ventana", "vanilla", "extrema", "k", "que es"))
    print("  %-8s %9.1f %9.1f %8.3f %s  (px %d,%d radio %d)" %
          ("p95", p95_a, p95_b, k, m.get("que", ""), int(px), int(py), radio))
    print("  %-8s %9.1f %9.1f %8.3f %s" % ("p50", p50_a, p50_b,
                                            (p50_b / p50_a) if p50_a > 1.0 else float("nan"),
                                            "(el fondo, para contexto: no se exige)"))

    # control duro: la pared del fondo (terreno)
    pared = None
    regiones = esc.get("regiones", [])
    if control is not None:
        # [DELTA] R3-particulas (2026-11-30): la region de control se puede fijar por CLI. Hace falta
        # porque la ventana buena se elige MIRANDO la primera foto (donde el charco de la redstone es de
        # medio tono), y el `escena.json` de ese brazo se escribe antes de verla. (o_-)
        regiones = [dict(nombre="pared", x=control[0], y=control[1], ancho=control[2], alto=control[3],
                         que="control por CLI")]
    for r in regiones:
        if r.get("nombre") != "pared":
            continue
        x0, y0 = int(r["x"]), int(r["y"])
        w, h = int(r["ancho"]), int(r["alto"])
        va = float(np.median(La[y0:y0 + h, x0:x0 + w]))
        vb = float(np.median(Lb[y0:y0 + h, x0:x0 + w]))
        pared = (va, vb, vb / va if va > 1.0 else float("nan"))
        print("  %-8s %9.1f %9.1f %8.3f %s  (px %d..%d, %d..%d)" %
              ("pared", va, vb, pared[2], r.get("que", ""), x0, x0 + w, y0, y0 + h))
    print()

    fallos = []
    if p95_a < P95_MIN_VANILLA:
        print("VEREDICTO PARTICULA: SIN MEDIDA (la rafaga no se ve: p95 de vanilla %.1f < %.0f;"
              " o no se lanzo, o cae fuera de la ventana)" % (p95_a, P95_MIN_VANILLA))
        return 3
    if pared is None:
        print("VEREDICTO PARTICULA: SIN MEDIDA (escena.json no trae la region `pared`: sin control duro"
              " el cociente de la particula no distingue 'R3-particulas funciona' de 'la ley no entro')")
        return 3

    if pared[2] > K_PARED_MAX:
        fallos.append("la PARED del fondo no se hunde (k=%.3f > %.2f): la ley de oscuridad no esta"
                      " entrando en esta sala y el cociente de la particula no diria nada"
                      % (pared[2], K_PARED_MAX))
    if p95_a < P95_MIN_VANILLA:
        fallos.append("la rafaga vale %.1f en vanilla (< %.0f): no hay nada que apagar"
                      % (p95_a, P95_MIN_VANILLA))
    if k > K_PARTICULA_MAX:
        fallos.append("la PARTICULA no se apaga (k=%.3f > %.2f): el shader de particulas no esta"
                      " llevando el campo ni el bloque de oscuridad (antes de R3-particulas vale 1,000)"
                      % (k, K_PARTICULA_MAX))

    print()
    if fallos:
        print("VEREDICTO PARTICULA: FALLA")
        for f_ in fallos:
            print("  [FALLA] " + f_)
        return 1
    print("VEREDICTO PARTICULA: PASA (rafaga p95 %.1f -> %.1f = k %.3f = -%.1f %%; pared k=%.3f: la"
          " particula obedece la misma ley)" % (p95_a, p95_b, k, (1.0 - k) * 100.0, pared[2]))
    return 0


if __name__ == "__main__":
    sys.exit(main())
