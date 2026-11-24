# -*- coding: utf-8 -*-
"""
R0: QUE CUBRE EL CAMPO CUANDO SE APAGA LA LUZ DE BLOQUE DE VANILLA.

Escena `reemplazo` del banco (`scripts/luz_captura.ps1`) con el instrumento
`organellium.light.sinVanilla=true` (u_OrgField.w = 9): la pata de bloque de vanilla vale cero en
el pixel, asi que un charco que se vea es NUESTRO. La foto contesta la unica pregunta que
dimensiona el trabajo del dueno unico (plan `docs/plans/luz-estado-unico.md`, seccion 8):

    cuanta superficie iluminada por un emisor queda fuera de nuestro campo.

SIN UMBRALES ABSOLUTOS: cada charco se compara contra el SUELO SIN LUZ de la MISMA foto (el punto
a 20 bloques de las dos antorchas vecinas). Una escena se juzga con su propio control
(landmine 16: una sonda sin control compara cero con cero).

GATES
  A  log: `sinVanilla=true`, `w=9`, `compilados>0` y `rotos=0`. Sin esto la medida no vale: un
     cache de SPIR-V bloqueado publica los shaders del disco (landmine 218).
  B  foto `reemplazo`: los 5 emisores DENTRO de la caja tienen que encender el suelo a >= 2x el
     suelo sin luz. Es la prueba de que no hay agujero dentro de la cobertura.
  C  foto `reemplazo`: el emisor FUERA de la caja (176) tiene que dejar el suelo a 0,5..1,25x el
     suelo sin luz: ni charco (nuestro campo no llega) NI cielo (el chunk esta cargado). El piso
     inferior es lo que impide que un chunk sin cargar pase como "sin luz" (falso aprobado).
  D  sonda: el atlas HORNEADO tiene dato en los 5 de dentro (`v != 0x0`) y no en el de fuera.
DATO (no gate): la foto `borde`, con la camara 40 bloques al oeste. Si el borde de la cobertura
se mueve con el jugador, aqui se ve: es el defecto que el nivel grueso (R1) tiene que quitar.
"""

import json
import os
import re
import sys

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import estres_check as E          # base_camara / proyectar / ALTO_OJO: la MISMA geometria (o_-)

FACTOR_DENTRO = 2.0      # el charco tiene que DUPLICAR el suelo sin luz
FACTOR_FUERA_MAX = 1.25  # el control negativo no puede pasar de 1.25x el suelo sin luz
FACTOR_FUERA_MIN = 0.5   # ...ni bajar: seria cielo, o sea chunk sin cargar
R_PIX = 9


def _luma(img, px, py, r=R_PIX):
    """Maximo y mediana de la luma en una ventana: el maximo es la luz del charco, la mediana el
    suelo que se ve. Se devuelve el maximo porque el charco tiene borde. (o_-)"""
    h, w, _ = img.shape
    x0, x1 = max(0, px - r), min(w, px + r + 1)
    y0, y1 = max(0, py - r), min(h, py + r + 1)
    sub = img[y0:y1, x0:x1]
    lum = 0.2126 * sub[:, :, 0] + 0.7152 * sub[:, :, 1] + 0.0722 * sub[:, :, 2]
    return float(lum.max()), float(np.median(lum)), (x0, y0, x1, y1)


def _proyectar_vista(escena, vista, punto):
    cam = dict(escena["camara"])
    cam["x"] = vista.get("ojoX", cam["x"])
    f, der, arriba = E.base_camara(cam, vista["yaw"])
    ojo = np.array([cam["x"], cam["y"] + E.ALTO_OJO, cam["z"]], dtype=np.float64)
    w = int(cam.get("foto", 1920))
    h = int(cam.get("fila", 1080))
    sx, sy, dist = E.proyectar(punto, ojo, f, der, arriba, cam["fov"], w, h)
    return sx, sy, dist, cam


def _dentro_de_caja(x, ojo_x, box=20, lado=16):
    """El ancla es la seccion del jugador y el origen `ancla - BOX/2` (VoxelOccupancyBuffer.ensureAnchor)."""
    ancla = int(np.floor(ojo_x / lado))
    ox = ancla - box // 2
    return ox, bool((ox * lado) <= x < ((ox + box) * lado))


def main():
    if len(sys.argv) < 2:
        print("uso: python scripts/reemplazo_check.py <carpeta> [--log <ruta>]")
        return 2
    carpeta = sys.argv[1].rstrip("/\\")
    log = None
    for i, a in enumerate(sys.argv):
        if a == "--log" and i + 1 < len(sys.argv):
            log = sys.argv[i + 1]
    if log is None:
        padre = os.path.dirname(carpeta)
        cands = [os.path.join(os.path.dirname(padre), os.path.basename(carpeta) + ".log"),
                 os.path.join(padre, os.path.basename(carpeta) + ".log")]
        log = next((c for c in cands if os.path.exists(c)), None)
    if log is None or not os.path.exists(log):
        print("no encuentro el log de la corrida (pasa --log)")
        return 2

    with open(os.path.join(carpeta, "escena.json"), "r", encoding="utf-8") as fh:
        escena = json.load(fh)
    with open(log, "r", encoding="utf-8", errors="replace") as fh:
        texto = fh.read()

    print("carpeta: %s" % carpeta)
    print("log    : %s" % log)
    fallos = []

    # ---------------- GATE A: sin el instrumento encendido esto no mide nada ----------------
    print("\n== A. el instrumento y el binario ==")
    m = re.search(r"sinVanilla=(\w+) => w=(\d+)", texto)
    if m:
        print("  sinVanilla=%s => w=%s" % (m.group(1), m.group(2)))
        if m.group(1) != "true" or m.group(2) != "9":
            fallos.append("A: el instrumento no esta encendido (sinVanilla=%s w=%s)" % (m.group(1), m.group(2)))
    else:
        fallos.append("A: no hay linea `sinVanilla=... => w=...` (log de otra version?)")
    sp = re.findall(r"\[spirv\] pedidos=\d+ aciertos=(\d+) compilados=(\d+) acierto=\d+% "
                    r"leidos=\S+ ms_compilado=\S+ rotos=(\d+)", texto)
    if sp:
        aciertos, compilados, rotos = sp[-1]
        print("  spirv: compilados=%s aciertos=%s rotos=%s" % (compilados, aciertos, rotos))
        if int(compilados) == 0:
            fallos.append("A: compilados=0 => el cache de SPIR-V estaba bloqueado (landmine 218)")
        if int(rotos) != 0:
            fallos.append("A: rotos=%s: hay shaders que no compilan" % rotos)
    else:
        fallos.append("A: no hay linea de [spirv]")

    # ---------------- las sondas (el atlas, independiente del shader) ----------------
    sondas = {}
    for mm in re.finditer(r"\[sonda fija\] n=1 \((\d+),(?:-?\d+),(\d+)\).*?v=0x([0-9a-fA-F]+)",
                          texto):
        sondas[int(mm.group(1))] = mm.group(3).lower()
    print("\n== D. el atlas horneado (sonda, n=1) ==")
    for pt in escena["puntos"]:
        if pt["emisor"] < 0:
            continue
        x = pt["x"]
        v = sondas.get(x)
        print("  sonda x=%4d  v=%s" % (x, ("0x" + v) if v is not None else "SIN LINEA"))

    # ---------------- las fotos ----------------
    ref_punto = next((p for p in escena["puntos"] if p["emisor"] < 0), None)
    if ref_punto is None:
        print("la escena no tiene punto de referencia (emisor = -1)")
        return 2

    for vista in escena["vistas"]:
        nombre = vista["nombre"]
        ruta = os.path.join(carpeta, "screenshots", nombre + ".png")
        if not os.path.exists(ruta):
            fallos.append("%s: falta la foto" % nombre)
            continue
        img = np.asarray(Image.open(ruta).convert("RGB")).astype(np.float32)
        sx, sy, dist, cam = _proyectar_vista(escena, vista, (ref_punto["x"], ref_punto["y"],
                                                             ref_punto["z"]))
        if sx is None:
            fallos.append("%s: el punto de referencia no esta en la vista" % nombre)
            continue
        ref, _, _ = _luma(img, int(sx), int(sy))
        print("\n== %s. referencia (suelo sin luz, x=%d) = %.1f en (%.0f,%.0f)"
              % (nombre.upper(), ref_punto["x"], ref, sx, sy))
        print("   %-5s %-6s %-7s %-9s %-8s %-6s %s" % ("x", "dist", "caja", "luma", "ratio", "", "veredicto"))

        principal = (nombre == "reemplazo")
        for pt in escena["puntos"]:
            x = pt["x"]
            px, py, d, _ = _proyectar_vista(escena, vista, (x, pt["y"], pt["z"]))
            if px is None or not (0 <= px < img.shape[1] and 0 <= py < img.shape[0]):
                if principal:
                    fallos.append("%s: x=%d no cae en la foto" % (nombre, x))
                continue
            lum, med, caja = _luma(img, int(px), int(py))
            ratio = lum / max(ref, 1e-6)
            ox, dentro = _dentro_de_caja(x, cam["x"])
            etiqueta = "dentro" if dentro else "FUERA"
            if pt["emisor"] < 0:
                verdicto = "referencia"
            elif principal and dentro:
                verdicto = "PASA" if ratio >= FACTOR_DENTRO else "FALLA (sin charco)"
                if ratio < FACTOR_DENTRO:
                    fallos.append("%s: x=%d dentro de la caja y SIN charco (ratio %.2f)"
                                  % (nombre, x, ratio))
            elif principal and not dentro:
                if ratio > FACTOR_FUERA_MAX:
                    verdicto = "FALLA (charco fuera de la caja)"
                    fallos.append("%s: x=%d fuera de la caja y con charco (ratio %.2f)"
                                  % (nombre, x, ratio))
                elif ratio < FACTOR_FUERA_MIN:
                    verdicto = "FALLA (no se ve el suelo: chunk?)"
                    fallos.append("%s: x=%d fuera de la caja y sin suelo visible (ratio %.2f)"
                                  % (nombre, x, ratio))
                else:
                    verdicto = "PASA (suelo, sin charco)"
            else:
                verdicto = "dato" + ("" if dentro else " (fuera)")
            print("   %-5d %-6.0f %-7s %-9.1f %-8.2f %-6s %s"
                  % (x, d, etiqueta, lum, ratio, "", verdicto))
            if pt["emisor"] >= 0 and x in sondas:
                v = sondas[x]
                if dentro and v == "0":
                    fallos.append("D: x=%d dentro de la caja y el atlas dice vet0 (sin dato)" % x)
                if not dentro and principal and v != "0":
                    print("      ^ OJO: fuera de la caja pero el atlas tiene dato (v=0x%s)" % v)

    print("\n===== VEREDICTO R0 =====")
    if fallos:
        for f in fallos:
            print("  FALLA: " + f)
        print("  VEREDICTO REEMPLAZO: FALLA (%d)" % len(fallos))
        return 1
    print("  los 5 emisores dentro de la caja encienden el suelo con NUESTRO campo")
    print("  el de fuera no enciende nada y el suelo se ve (no es un chunk sin cargar)")
    print("  VEREDICTO REEMPLAZO: PASA")
    return 0


if __name__ == "__main__":
    sys.exit(main())
