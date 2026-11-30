# -*- coding: utf-8 -*-
"""[DELTA] R3b (2026-11-24) LA PUERTA DE LA ENTIDAD: EL MOB SE APAGA COMO EL SUELO.

QUE MIDE (gate 7 del plan `docs/plans/luz-estado-unico.md`): con el preset de oscuridad encendido, un
mob junto a una antorcha tiene que apagarse IGUAL que el suelo que pisa. Antes de R3b los 11 shaders de
entidad no llevaban el bloque de D0: el suelo se hundia con `extrema` y el mob se quedaba igual.

COMO SE MIDE, Y POR QUE ASI: dos corridas del MISMO mundo (fresco en cada brazo), la MISMA camara y el
MISMO sha, cambiando solo el preset (`vanilla` contra `extrema`). Para cada superficie:

    k = mediana(luma_extrema) / mediana(luma_vanilla)

El albedo (la textura) se CANCELA en el cociente, asi que lo que queda es la LEY. Se mide el CUERPO del
mob (oveja blanca quieta) y un trozo de SUELO a la misma distancia de la antorcha. Las dos cosas tienen
que dar el MISMO `k` dentro de la tolerancia.

LAS TRES PUERTAS:
  1. CONTROL DURO: el punto del suelo LEJOS de la antorcha (`oscuro`) se hunde (k_oscuro <= 0.90). Es
     donde `cuevas = 0` actua; junto a la antorcha el suelo solo pierde ~5 % (medido) y eso no basta
     para decir "la ley esta entrando en esta sala" (landmine 16: comparar cero con cero).
  2. LA ENTIDAD SE APAGA (k_mob <= 0.95). ANTES DE R3b esto valia 1.000 POR CONSTRUCCION (el shader de
     entidad no tenia el bloque): es la senal que separa "R3b funciona" de "R3b no esta".
  3. MISMO TONO: |k_mob - k_suelo| <= 0.12.

EL PREMISA SE COMPRUEBA, NO SE SUPONE: las dos `[sonda fija]` del mob y del suelo tienen que dar el
MISMO nivel (o +-1). Si difieren, los dos puntos reciben luz distinta y el cociente esta comparando otra
cosa; el verificador lo dice y NO da veredicto.

OJO AL TAMANO DEL EFECTO: los dos `k` son iguales SOLO si los dos puntos tienen la MISMA luz. Aun con el
mismo nivel, `gamma` muerde mas en el punto mas oscuro (es una potencia), asi que la tolerancia es 0.12
y no 0.02: medido, mob 0.877 contra suelo 0.951 (7,4 puntos) con un nivel de diferencia.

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

K_OSCURO_MAX = 0.90   # el suelo LEJOS de la antorcha TIENE que hundirse (control duro)
K_MOB_MAX = 0.95      # y el mob tambien: sin R3b vale 1.000
TOL_TONO = 0.12       # cuanto se pueden separar los dos cocientes
LUMA_MIN = 40.0       # por debajo de esto el cociente del mob/suelo se calcula sobre ruido
LUMA_MIN_OSCURO = 15.0  # el punto oscuro esta cerca del negro por diseno: solo se exige que no sea 1


def luma(img):
    return 0.2126 * img[:, :, 0] + 0.7152 * img[:, :, 1] + 0.0722 * img[:, :, 2]


def leer_png(carpeta, nombre):
    ruta = os.path.join(carpeta, "screenshots", nombre + ".png")
    if not os.path.exists(ruta):
        return None
    return np.asarray(Image.open(ruta).convert("RGB"), dtype=np.float64)


def ventana(img, px, py, radio):
    """Mediana de la luma en una ventana cuadrada, recortada a la foto. (o_-)"""
    alto, ancho = img.shape[0], img.shape[1]
    x0 = max(0, int(round(px)) - radio)
    x1 = min(ancho, int(round(px)) + radio + 1)
    y0 = max(0, int(round(py)) - radio)
    y1 = min(alto, int(round(py)) + radio + 1)
    if x1 <= x0 or y1 <= y0:
        return None
    return float(np.median(luma(img[y0:y1, x0:x1])))


def sondas_del_log(carpeta):
    """(nivel_mob, nivel_suelo) leidos del log del brazo, o (None, None). (o_-)

    El banco escribe `build/<tag>.log` junto a `build/shots/<tag>/`; si no esta, se avisa.
    """
    tag = os.path.basename(carpeta.rstrip("/\\"))
    log = os.path.join(os.path.dirname(os.path.dirname(carpeta.rstrip("/\\"))), tag + ".log")
    if not os.path.exists(log):
        return None, None, None
    niveles = {}
    patron = re.compile(r"\[sonda fija\] n=\d+ \((-?\d+),(-?\d+),(-?\d+)\).*?nivel=(-?\d+)")
    for linea in open(log, encoding="utf-8", errors="replace"):
        m = patron.search(linea)
        if not m:
            continue
        clave = (int(m.group(1)), int(m.group(2)), int(m.group(3)))
        niveles[clave] = int(m.group(4))
    return niveles, log, tag


def main():
    if len(sys.argv) < 3:
        print("uso: python scripts/mob_check.py <carpeta-vanilla> <carpeta-extrema>")
        return 2
    a = sys.argv[1].rstrip("/\\")
    b = sys.argv[2].rstrip("/\\")

    ruta_esc = os.path.join(a, "escena.json")
    if not os.path.exists(ruta_esc):
        ruta_esc = os.path.join(b, "escena.json")
    if not os.path.exists(ruta_esc):
        print("no encuentro escena.json en ninguna de las dos carpetas (se corrio con -Escena mob?)")
        return 2
    with open(ruta_esc, "r", encoding="utf-8") as fh:
        esc = json.load(fh)

    vista = None
    for v in esc.get("vistas", []):
        if v.get("nombre") == "mob":
            vista = v
            break
    if vista is None:
        print("escena.json no trae la vista `mob`: esta carpeta no es de la escena mob")
        return 2
    fov = float(esc.get("fov", 70.0))
    ancho = int(esc.get("foto", 1920))
    alto = int(esc.get("fila", 1080))

    img_a = leer_png(a, "mob")
    img_b = leer_png(b, "mob")
    if img_a is None or img_b is None:
        print("FALTA la foto `mob.png` en %s" % ("vanilla" if img_a is None else "extrema"))
        return 2
    if img_a.shape != img_b.shape:
        print("las dos fotos no miden lo mismo: %s vs %s" % (img_a.shape, img_b.shape))
        return 2

    f, der, arriba = E.base_camara(vista, vista["yaw"])
    ojo = np.array([vista["x"], vista["y"] + E.ALTO_OJO, vista["z"]], dtype=np.float64)

    print("vanilla : %s" % a)
    print("extrema : %s" % b)
    print("cociente k = mediana(extrema) / mediana(vanilla); el albedo se cancela")
    print()
    print("  %-6s %9s %9s %7s %s" % ("punto", "vanilla", "extrema", "k", "que es"))
    medido = {}
    for m in esc.get("medidas", []):
        px, py, dist = E.proyectar(np.array([m["x"], m["y"], m["z"]], dtype=np.float64), ojo,
                                   f, der, arriba, fov, ancho, alto)
        if px is None:
            print("  %-6s FUERA DE CUADRO" % m["nombre"])
            continue
        radio = int(m.get("radio", 12))
        va = ventana(img_a, px, py, radio)
        vb = ventana(img_b, px, py, radio)
        if va is None or vb is None:
            print("  %-6s la ventana cae fuera de la foto" % m["nombre"])
            continue
        k = (vb / va) if va > 1.0 else float("nan")
        medido[m["nombre"]] = (va, vb, k, px, py)
        print("  %-6s %9.1f %9.1f %7.3f %s  (px %d,%d)" %
              (m["nombre"], va, vb, k, m.get("que", ""), int(px), int(py)))

    print()
    fallos = []
    if "mob" not in medido or "suelo" not in medido:
        print("VEREDICTO ENTIDAD: SIN MEDIDA (faltan puntos: %s)" % sorted(medido))
        return 3

    va_mob, vb_mob, k_mob, _, _ = medido["mob"]
    va_sue, vb_sue, k_sue, _, _ = medido["suelo"]

    if va_mob < LUMA_MIN or va_sue < LUMA_MIN:
        print("VEREDICTO ENTIDAD: SIN MEDIDA (de noche y sin antorcha no hay nada que medir:"
              " vanilla mob %.1f / suelo %.1f < %.0f)" % (va_mob, va_sue, LUMA_MIN))
        return 3

    # control duro: la zona oscura de la sala TIENE que hundirse (es donde actua `cuevas`)
    if "oscuro" not in medido:
        print("VEREDICTO ENTIDAD: SIN MEDIDA (falta el punto `oscuro`: sin control duro, un cociente"
              " del mob no distingue 'R3b funciona' de 'la ley no entro en la sala')")
        return 3
    va_osc, vb_osc, k_osc, _, _ = medido["oscuro"]
    if va_osc < LUMA_MIN_OSCURO:
        print("VEREDICTO ENTIDAD: SIN MEDIDA (el punto oscuro ya esta a %.1f en vanilla: no hay nada"
              " que hundir, el montaje no es el que se cree)" % va_osc)
        return 3

    # el premisa: las dos sondas tienen que leer el MISMO nivel de atlas
    niveles, log, tag = sondas_del_log(a)
    if niveles is None:
        print("AVISO: no encuentro %s: no puedo comprobar que los dos puntos reciban la misma luz"
              % (os.path.join("build", "<tag>.log")))
    else:
        c_mob = None
        c_sue = None
        for s in esc.get("sondas", []):
            clave = (int(s["x"]), int(s["y"]), int(s["z"]))
            if clave not in niveles:
                continue
            if "mob" in str(s.get("que", "")):
                c_mob = niveles[clave]
            elif "suelo" in str(s.get("que", "")):
                c_sue = niveles[clave]
        if c_mob is not None and c_sue is not None:
            print("sondas del log (%s): nivel mob=%d, nivel suelo=%d" % (tag, c_mob, c_sue))
            if abs(c_mob - c_sue) > 1:
                fallos.append("los dos puntos reciben luz DISTINTA (nivel %d contra %d): mueve la"
                              " antorcha o el punto de suelo antes de creer el cociente"
                              % (c_mob, c_sue))
        else:
            print("AVISO: el log no trae las dos sondas con su coordenada; premisa sin comprobar")

    if k_osc > K_OSCURO_MAX:
        fallos.append("la ZONA OSCURA no se hunde (k=%.3f > %.2f): la ley de oscuridad no esta entrando"
                      " en esta sala y el cociente del mob no diria nada" % (k_osc, K_OSCURO_MAX))
    if k_mob > K_MOB_MAX:
        fallos.append("el MOB no se apaga (k=%.3f > %.2f): el shader de entidad no esta llevando el"
                      " bloque de oscuridad (antes de R3b vale 1.000)" % (k_mob, K_MOB_MAX))
    if abs(k_mob - k_sue) > TOL_TONO:
        fallos.append("el mob y el suelo NO se apagan igual (k mob=%.3f contra k suelo=%.3f,"
                      " |d|=%.3f > %.2f): la entidad no entrega la misma ley que el terreno"
                      % (k_mob, k_sue, abs(k_mob - k_sue), TOL_TONO))

    print()
    if fallos:
        print("VEREDICTO ENTIDAD: FALLA")
        for f in fallos:
            print("  [FALLA] " + f)
        return 1
    print("VEREDICTO ENTIDAD: PASA (mob k=%.3f, suelo k=%.3f, zona oscura k=%.3f: la entidad se apaga"
          " como el suelo y la ley esta entrando en la sala)" % (k_mob, k_sue, k_osc))
    return 0


if __name__ == "__main__":
    sys.exit(main())
