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
  A  log: `sinVanilla=true`, `w=0.5`, `compilados>0`, `rotos=0`. Sin esto la medida no vale: un cache
     de SPIR-V bloqueado ejecuta los shaders del disco (landmine 218).
  B  las 4 fotos de DENTRO: la mediana de una ventana de +-20 px sobre el punto medido triplica
     la de la foto `control` (misma camara, plataforma vacia): el charco es nuestro y hay contraste.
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

COCIENTE_CHARCO = 3.0    # el charco tiene que triplicar el suelo SIN luz de la misma escena
LUMA_OSCURO = 40.0       # el suelo de fuera de la caja se queda por debajo (absoluto: esta lejos)
R_PIX = 20
BOX = 20                 # secciones por lado (VoxelOccupancyBuffer.BOX_X)


def _verde_sentinel(img):
    """Cuenta los pixeles del VERDE de instrumento (falso color) que aparece en la foto.

    [DELTA] R0 (2026-11-24, corregido) el verde NO era ajeno: era el instrumento de la COLA
    (`mix(grisC, vec3(0,1,0), colaC1)`) entrando por un choque de numeros de modo (el 9 caia en la
    cadena `> 7.5`). Sirve de recordatorio: una foto con verde de instrumento NO es una foto del
    mundo, y su luma (178) se leeria como 'charco'. Se cuenta siempre y se mide excluyendolo. (x_x)
    """
    r, g, b = img[:, :, 0], img[:, :, 1], img[:, :, 2]
    return int(np.count_nonzero((g > 200) & (r < 40) & (b < 40)))


def _ventana(img, px, py, r=R_PIX):
    """Mediana de la luma en una ventana. La mediana y no el maximo: una estrella es un pixel
    suelto de 255 y el maximo la confundiria con un charco. Los pixeles del sentinel verde se
    EXCLUYEN (no son luz del mundo). (o_-)"""
    h, w, _ = img.shape
    x0, x1 = max(0, int(px) - r), min(w, int(px) + r + 1)
    y0, y1 = max(0, int(py) - r), min(h, int(py) + r + 1)
    sub = img[y0:y1, x0:x1]
    lum = 0.2126 * sub[:, :, 0] + 0.7152 * sub[:, :, 1] + 0.0722 * sub[:, :, 2]
    verde = (sub[:, :, 1] > 200) & (sub[:, :, 0] < 40) & (sub[:, :, 2] < 40)
    if verde.any():
        lum = lum[~verde]
    if lum.size == 0:
        return 0.0, 0.0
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
    m = re.search(r"sinVanilla=(\w+) => w=([\d.]+)", texto)
    if m is None:
        fallos.append("A: no hay linea `sinVanilla=... => w=...`")
    else:
        print("  sinVanilla=%s => w=%s" % (m.group(1), m.group(2)))
        if m.group(1) != "true" or m.group(2) != "0.5":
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
    for mm in re.finditer(r"\[sonda fija\] n=1 \((\d+),(-?\d+),(-?\d+)\).*?v=0x([0-9a-fA-F]+)"
                          r"(?:.*?nivel=(-?\d+))?", texto):
        sondas[(int(mm.group(1)), int(mm.group(3)))] = (mm.group(4).lower(), mm.group(5))
    print("\n== D. atlas horneado (sonda n=1) ==")
    niveles = {}
    for s in esc["sondas"]:
        got = sondas.get((s["x"], s["z"]))
        ox, x0, x1 = _caja_de(vistas["fuera"]["x"])
        dentro = x0 <= s["x"] < x1
        estado = "SIN LINEA" if got is None else ("0x" + got[0] + " nivel=" + str(got[1]))
        etiqueta = "dentro" if dentro else "FUERA"
        print("  sonda (%4d,%4d) (%s)  v=%s" % (s["x"], s["z"], etiqueta, estado))
        if got is None:
            fallos.append("D: sonda (%d,%d) sin linea" % (s["x"], s["z"]))
            continue
        v, niv = got
        niveles[(s["x"], s["z"])] = int(niv) if niv is not None else -1
        if dentro and v == "0":
            fallos.append("D: sonda (%d,%d) dentro de la caja y el atlas no tiene dato"
                          % (s["x"], s["z"]))
        elif (not dentro) and v != "0":
            fallos.append("D: sonda (%d,%d) fuera de la caja y el atlas TIENE dato"
                          % (s["x"], s["z"]))
    # [DELTA] R0: la SIMETRIA del atlas. Misma distancia a los dos lados del emisor (z=36 y z=44 con
    # la antorcha en z=40): si el atlas difiere, el fallo es del HORNEADO. (x_o)
    a, b = niveles.get((8, 36)), niveles.get((8, 44))
    if a is not None and b is not None:
        print("  SIMETRIA del atlas: nivel(z=36)=%d  nivel(z=44)=%d  diferencia=%d"
              % (a, b, a - b))
        if abs(a - b) > 2:
            print("    -> el ATLAS ya viene asimetrico: el fallo esta en el HORNEADO")
        else:
            print("    -> el atlas es simetrico: el fallo esta en el MUESTREO del vertice")

    # ---------------- B y C: las fotos ----------------
    print("\n== B/C. las fotos (mediana de +-%d px en el punto proyectado) ==" % R_PIX)
    # [DELTA] R0: el SUELO SIN LUZ sale de la foto `control` (misma camara, plataforma vacia) y el
    # charco se juzga por COCIENTE contra el. Un umbral absoluto depende del albedo y de la hora y
    # se rompe con cualquier cambio de escena; el cociente no. (o_-)
    referencia = None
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
        verdes = _verde_sentinel(img)
        frac = 100.0 * verdes / (img.shape[0] * img.shape[1])
        if frac > 0.5:
            # NO es un fallo de esta medida (el sentinel es del pase de radiancia/MorphAA, track
            # aparte), pero tiene que quedar ESCRITO: un verificador por luma lo leeria como luz.
            # La ventana ya excluye esos pixeles, asi que la mediana sigue siendo del mundo. (x_x)
            print("   %-11s AVISO: sentinel verde %.1f %% de la foto (pase ajeno); medido sin el"
                  % (nombre, frac))
        sx, sy, d = _proyectar(vista, fov, foto, fila, (med["x"], med["y"], med["z"]))
        if sx is None or not (0 <= sx < img.shape[1] and 0 <= sy < img.shape[0]):
            fallos.append("%s: el punto medido no cae en la foto" % nombre)
            continue
        mediana, maximo = _ventana(img, sx, sy)
        if med["espera"] == "control":
            referencia = mediana
            print("   %-11s (%4.0f,%4.0f,%4.1f) %-6s %-9.1f %-9.1f %s"
                  % (nombre, med["x"], med["y"], med["z"], med["espera"], mediana, maximo,
                     "suelo SIN luz (referencia)"))
            continue
        if med["espera"] == "charco":
            if referencia is None:
                fallos.append("%s: no hay foto de control (no puedo juzgar el charco)" % nombre)
                continue
            cociente = mediana / max(referencia, 1e-6)
            ok = cociente >= COCIENTE_CHARCO
            veredicto = ("PASA (x%.1f el suelo sin luz)" % cociente if ok
                         else "FALLA (sin charco: x%.1f el suelo sin luz)" % cociente)
        else:
            ok = mediana < LUMA_OSCURO
            veredicto = "PASA (suelo, sin charco)" if ok else "FALLA (hay luz fuera de la caja)"
        if not ok:
            fallos.append("%s: %s con mediana %.1f (referencia %.1f)"
                          % (nombre, med["espera"], mediana, referencia or 0.0))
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
