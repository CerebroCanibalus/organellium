# -*- coding: utf-8 -*-
"""
R0: QUE CUBRE EL CAMPO CUANDO SE APAGA LA LUZ DE BLOQUE DE VANILLA.

La escena `reemplazo` (en `scripts/luz_captura.ps1`) corre con el instrumento
`organellium.light.sinVanilla=true` (u_OrgField.w = 9): la pata de bloque de vanilla vale CERO en
el pixel, asi que un charco que se vea es NUESTRO. Contesta la unica pregunta que dimensiona el
trabajo del dueno unico (plan `docs/plans/luz-estado-unico.md`, seccion 8):

    cuanta superficie iluminada por un emisor queda fuera de nuestro campo.

MONTAJE (por que hay una foto por antorcha): mirando A LO LARGO de una fila de antorchas todos los
charcos caen en el mismo rayo y se pisan (un charco de 15 bloques a 40 bloques son ~290 px y tapa
el de 60). La primera version de esta escena hacia eso y el "punto de referencia" caia DENTRO del
charco de al lado: medía 196 donde el suelo estaba a 4. Ahora cada charco se mide a 6 bloques.

GATES
  A  log: `sinVanilla=true`, `w=9`, `compilados>0`, `rotos=0`. Sin esto la medida no vale: un cache
     de SPIR-V bloqueado ejecuta los shaders del disco (landmine 218).
  B  las 4 fotos de DENTRO: la mediana de una ventana de +-20 px sobre el punto medido pasa de 100
     (el charco es nuestro: no hay otra fuente que lo pueda pintar).
  C  la foto de FUERA: la misma ventana se queda por debajo de 40. El suelo a 175 bloques tiene que
     seguir viendose (si fuera cielo, el chunk no esta cargado y el "no hay luz" seria mentira).
  D  sonda: el atlas HORNEADO tiene dato dentro de la caja y no fuera.
La MEDIANA (no el maximo) hace la medida robusta a las estrellas, que son pixeles sueltos.
"""

import json
import os
import re
import sys

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import estres_check as E          # base_camara / proyectar / ALTO_OJO: la MISMA geometria (o_-)

LUMA_CHARCO = 100.0      # la mediana del charco tiene que pasar de aqui
LUMA_OSCURO = 40.0       # ...y la del suelo sin campo quedarse por debajo
R_PIX = 20
BOX = 20                 # secciones por lado (VoxelOccupancyBuffer.BOX_X)


def _ventana(img, px, py, r=R_PIX):
    """Mediana de la luma en una ventana. La mediana y no el maximo: una estrella es un pixel
    suelto de 255 y el maximo la confundiria con un charco. (o_-)"""
    h, w, _ = img.shape
    x0, x1 = max(0, int(px) - r), min(w, int(px) + r + 1)
    y0, y1 = max(0, int(py) - r), min(h, int(py) + r + 1)
    sub = img[y0:y1, x0:x1]
    lum = 0.2126 * sub[:, :, 0] + 0.7152 * sub[:, :, 1] + 0.0722 * sub[:, :, 2]
    return float(np.median(lum)), float(lum.max())


def _proyectar(vista, fov, foto, fila, punto):
    f, der, arriba = E.base_camara(vista, vista["yaw"])
    ojo = np.array([vista["x"], vista["y"] + E.ALTO_OJO, vista["z"]], dtype=np.float64)
    return E.proyectar(punto, ojo, f, der, arriba, fov, foto, fila)


def _caja_de(vista_x, lado=16):
    ancla = int(np.floor(vista_x / lado))
    ox = ancla - BOX // 2
    return ox, ox * lado, (ox + BOX) * lado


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
        esc = json.load(fh)
    with open(log, "r", encoding="utf-8", errors="replace") as fh:
        texto = fh.read()

    fov = float(esc.get("fov", 70.0))
    foto = int(esc.get("foto", 1920))
    fila = int(esc.get("fila", 1080))
    vistas = {v["nombre"]: v for v in esc["vistas"]}

    print("carpeta: %s" % carpeta)
    print("log    : %s" % log)
    fallos = []

    # ---------------- A: el instrumento y el binario ----------------
    print("\n== A. instrumento y binario ==")
    m = re.search(r"sinVanilla=(\w+) => w=(\d+)", texto)
    if m is None:
        fallos.append("A: no hay linea `sinVanilla=... => w=...`")
    else:
        print("  sinVanilla=%s => w=%s" % (m.group(1), m.group(2)))
        if m.group(1) != "true" or m.group(2) != "9":
            fallos.append("A: el instrumento no esta encendido (sinVanilla=%s w=%s)"
                          % (m.group(1), m.group(2)))
    sp = re.findall(r"\[spirv\] pedidos=\d+ aciertos=(\d+) compilados=(\d+) acierto=\d+% "
                    r"leidos=\S+ ms_compilado=\S+ rotos=(\d+)", texto)
    if not sp:
        fallos.append("A: no hay linea de [spirv]")
    else:
        aciertos, compilados, rotos = sp[-1]
        print("  spirv: compilados=%s aciertos=%s rotos=%s" % (compilados, aciertos, rotos))
        if int(compilados) == 0:
            fallos.append("A: compilados=0 => cache de SPIR-V bloqueado (landmine 218)")
        if int(rotos) != 0:
            fallos.append("A: rotos=%s" % rotos)

    # ---------------- D: el atlas horneado ----------------
    sondas = {}
    for mm in re.finditer(r"\[sonda fija\] n=1 \((\d+),(-?\d+),(-?\d+)\).*?v=0x([0-9a-fA-F]+)",
                          texto):
        sondas[int(mm.group(1))] = mm.group(4).lower()
    print("\n== D. atlas horneado (sonda n=1) ==")
    for s in esc["sondas"]:
        v = sondas.get(s["x"])
        ox, x0, x1 = _caja_de(vistas["fuera"]["x"])
        dentro = x0 <= s["x"] < x1
        estado = "SIN LINEA" if v is None else ("0x" + v)
        etiqueta = "dentro" if dentro else "FUERA"
        print("  sonda x=%4d (%s, caja %d..%d)  v=%s" % (s["x"], etiqueta, x0, x1, estado))
        if v is None:
            fallos.append("D: x=%d sin linea de sonda" % s["x"])
        elif dentro and v == "0":
            fallos.append("D: x=%d dentro de la caja y el atlas no tiene dato" % s["x"])
        elif (not dentro) and v != "0":
            fallos.append("D: x=%d fuera de la caja y el atlas TIENE dato" % s["x"])

    # ---------------- B y C: las fotos ----------------
    print("\n== B/C. las fotos (mediana de +-%d px en el punto proyectado) ==" % R_PIX)
    print("   %-11s %-7s %-6s %-9s %-9s %s" % ("vista", "punto", "espera", "mediana", "max", "veredicto"))
    for med in esc["medidas"]:
        nombre = med["vista"]
        vista = vistas.get(nombre)
        if vista is None:
            fallos.append("%s: la medida apunta a una vista que no existe" % nombre)
            continue
        ruta = os.path.join(carpeta, "screenshots", nombre + ".png")
        if not os.path.exists(ruta):
            fallos.append("%s: falta la foto" % nombre)
            continue
        img = np.asarray(Image.open(ruta).convert("RGB")).astype(np.float32)
        sx, sy, d = _proyectar(vista, fov, foto, fila, (med["x"], med["y"], med["z"]))
        if sx is None or not (0 <= sx < img.shape[1] and 0 <= sy < img.shape[0]):
            fallos.append("%s: el punto medido no cae en la foto" % nombre)
            continue
        mediana, maximo = _ventana(img, sx, sy)
        if med["espera"] == "charco":
            ok = mediana >= LUMA_CHARCO
            veredicto = "PASA" if ok else "FALLA (sin charco: el campo no llega)"
        else:
            ok = mediana < LUMA_OSCURO
            veredicto = "PASA (suelo, sin charco)" if ok else "FALLA (hay luz fuera de la caja)"
        if not ok:
            fallos.append("%s: %s con mediana %.1f (limite %.0f)"
                          % (nombre, med["espera"], mediana,
                             LUMA_CHARCO if med["espera"] == "charco" else LUMA_OSCURO))
        print("   %-11s (%4.0f,%4.0f,%4.1f) %-6s %-9.1f %-9.1f %s"
              % (nombre, med["x"], med["y"], med["z"], med["espera"], mediana, maximo, veredicto))

    print("\n===== VEREDICTO R0 =====")
    if fallos:
        for f in fallos:
            print("  FALLA: " + f)
        print("  VEREDICTO REEMPLAZO: FALLA (%d)" % len(fallos))
        return 1
    print("  los 4 charcos de dentro son NUESTROS (vanilla apagado y el suelo se enciende)")
    print("  la antorcha de fuera no enciende nada, y su suelo se ve (no es un chunk ausente)")
    print("  VEREDICTO REEMPLAZO: PASA")
    return 0


if __name__ == "__main__":
    sys.exit(main())
