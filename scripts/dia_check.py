# -*- coding: utf-8 -*-
"""[DELTA] D0 (2026-11-24) LA PUERTA DE LA FOTO DE DIA: `extrema` no puede tocar la LUZ de dia.

POR QUE EXISTE: el plan (`docs/plans/luz-estado-unico.md` 9.4) pide "de dia identico" para CUALQUIER
preset. En JUnit eso se fija en la aritmetica (`OscuridadTest.elDiaNoSeTocaConEmisoresAlLado`), pero la
aritmetica no ve si el uniform LLEGA, ni si el bloque corre en los DOS shaders del terreno, ni si el
detector de sol (`skyTerm` crudo) se comporta como dice el papel. Eso solo lo dice una foto.

COMO SE USA (dos corridas del MISMO mundo, MISMA camara, MISMO sha; lo unico que cambia es el preset):

    powershell scripts/luz_captura.ps1 -Tag dia-vanilla -Escena reemplazo -Daytime 6000 -KeepSaves
    powershell scripts/luz_captura.ps1 -Tag dia-extrema  -Escena reemplazo -Daytime 6000 -KeepSaves -ExtraCfg organellium.lumina.oscuridad=extrema
    python scripts/dia_check.py build/shots/dia-vanilla build/shots/dia-extrema

QUE MIDE, Y QUE NO (medido el 24-11, primera corrida de la puerta): `control` (suelo sin emisor) sale
IDENTICO (max 0/255). En las vistas CON antorcha se movian ~500 pixeles hasta 245/255, y al mirar los
recortes era la COLUMNA DE HUMO de la antorcha: sus particulas (llama y humo) las tira el CLIENTE con
`animateTick` y un `RandomSource` propio, asi que cambian en cada corrida y no son el terreno (su sistema
es la fase R3 del plan). Medido: la mascara de diferencia cae en x 932..986 (el emisor proyectado esta en
x=960) y por ENCIMA de la punta de la antorcha (y 360..570 contra la punta en 560).

POR ESO LA PUERTA LAS NOMBRA EN VEZ DE ESCONDERLAS: toda diferencia tiene que caer dentro de la COLUMNA
de humo de un emisor de la escena (una caja vertical sobre su punta proyectada). Lo que se mueva FUERA de
esas columnas es luz, y ahi la tolerancia es 1/255 POR CANAL (no por luma: una perilla que solo moviera
el azul 3 unidades sigue siendo un fallo). Un anillo de luz mal apagado cae en el SUELO, decenas de
pixeles por debajo de la caja, asi que la puerta lo ve.

OJO CON LOS DOS BRAZOS: si `-KeepSaves` recicla un mundo escrito por un cliente que MURIO, la escena se
construye a medias y la comparacion miente (landmine 241). La senal barata es que el log del segundo
brazo diga `[oscuridad] ... ON`: sin esa linea no se esta midiendo el preset.

ASCII puro. (o_-)
"""

import json
import os
import sys

import numpy as np
from PIL import Image

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import estres_check as E          # base_camara / proyectar / ALTO_OJO: la MISMA geometria (o_-)

# Las vistas de la escena `reemplazo` que tienen sentido en la puerta del dia: `control` (suelo sin
# emisor) y las tres primeras `dentro*` (el charco de una antorcha). `fuera` se queda fuera a proposito:
# su antorcha esta a 176 bloques y su punto proyectado no cae en el suelo (medido, landmine 242).
VISTAS = ("control", "dentro8", "dentro40", "dentro80")

TOLERANCIA = 1.0     # unidades de 8 bits por canal: 1/255 es el umbral del plan. (o_-)
PLUMA_X = 40.0       # medio ancho de la columna de humo, en pixeles (medido: la mascara llega a +-28)
PLUMA_ALTO = 260.0   # cuanto puede subir el humo por encima de la punta, en pixeles (medido: 200)
PLUMA_BAJO = 20.0    # margen por debajo de la punta (la llama se apoya en ella)


def leer(carpeta, nombre):
    ruta = os.path.join(carpeta, "screenshots", nombre + ".png")
    if not os.path.exists(ruta):
        return None
    return np.asarray(Image.open(ruta).convert("RGB"), dtype=np.int16)


def proyectar(vista, punto, foto, fila):
    f, der, arriba = E.base_camara(vista, vista["yaw"])
    ojo = np.array([vista["x"], vista["y"] + E.ALTO_OJO, vista["z"]], dtype=np.float64)
    return E.proyectar(np.array(punto, dtype=np.float64), ojo, f, der, arriba, 70.0, foto, fila)


def caja_de_humo(vista, emisor, foto, fila):
    """La columna donde vive el humo de ESE emisor, en pixeles: (x0, x1, y0, y1). (o_-)"""
    px, py, dist = proyectar(vista, (emisor["x"] + 0.5, emisor["y"] + 0.7, emisor["z"] + 0.5), foto, fila)
    if px is None:
        return None
    x0 = max(0.0, px - PLUMA_X)
    x1 = min(float(foto), px + PLUMA_X)
    y0 = max(0.0, py - PLUMA_ALTO)
    y1 = min(float(fila), py + PLUMA_BAJO)
    return x0, x1, y0, y1


def main():
    if len(sys.argv) < 3:
        print("uso: python scripts/dia_check.py <carpeta-vanilla> <carpeta-extrema> [--tol N]")
        return 2
    a = sys.argv[1].rstrip("/\\")
    b = sys.argv[2].rstrip("/\\")
    tol = TOLERANCIA
    for i, arg in enumerate(sys.argv):
        if arg == "--tol" and i + 1 < len(sys.argv):
            tol = float(sys.argv[i + 1])

    ruta_esc = os.path.join(a, "escena.json")
    if not os.path.exists(ruta_esc):
        ruta_esc = os.path.join(b, "escena.json")
    if not os.path.exists(ruta_esc):
        print("no encuentro escena.json en ninguna de las dos carpetas")
        return 2
    with open(ruta_esc, "r", encoding="utf-8") as fh:
        esc = json.load(fh)
    vistas = {v["nombre"]: v for v in esc["vistas"]}
    fov = float(esc.get("fov", 70.0))
    foto = int(esc.get("foto", 1920))
    fila = int(esc.get("fila", 1080))

    print("vanilla : %s" % a)
    print("extrema : %s" % b)
    print("tolerancia FUERA de la columna de humo: %.0f/255 por canal" % tol)
    print()
    print("  %-10s %10s %10s %8s %8s %s" % ("vista", "max FUERA", "max pluma", "px pluma", "px fuera",
                                            "veredicto"))
    fallos = []
    medidas = 0
    for nombre in VISTAS:
        ia = leer(a, nombre)
        ib = leer(b, nombre)
        if ia is None or ib is None:
            print("  %-10s FALTA (en vanilla=%s, en extrema=%s)" % (nombre, ia is not None, ib is not None))
            fallos.append("%s: falta la foto en uno de los dos brazos" % nombre)
            continue
        if ia.shape != ib.shape:
            fallos.append("%s: las fotos no miden lo mismo (%s vs %s)" % (nombre, ia.shape, ib.shape))
            continue
        medidas += 1
        peor = np.abs(ia - ib).max(axis=2)
        cambia = peor > tol
        # las columnas de humo de los emisores de ESTA vista
        vista = vistas.get(nombre)
        en_pluma = np.zeros(peor.shape, dtype=bool)
        if vista is not None:
            for e in esc.get("emisores", []):
                caja = caja_de_humo(vista, e, foto, fila)
                if caja is None:
                    continue
                x0, x1, y0, y1 = caja
                en_pluma[int(y0):int(y1) + 1, int(x0):int(x1) + 1] = True
        fuera = cambia & (~en_pluma)
        dentro = cambia & en_pluma
        max_fuera = float(peor[~en_pluma].max()) if (~en_pluma).any() else 0.0
        max_dentro = float(peor[en_pluma].max()) if en_pluma.any() else 0.0
        ok = max_fuera <= tol
        print("  %-10s %10.0f %10.0f %8d %8d %s" % (nombre, max_fuera, max_dentro, int(dentro.sum()),
                                                    int(fuera.sum()), "OK" if ok else "FALLA"))
        if not ok:
            y, x = np.unravel_index(int(np.argmax(np.where(en_pluma, 0, peor))), peor.shape)
            fallos.append("%s: la LUZ se mueve %.0f/255 (>%.0f) en (%d,%d), FUERA de toda columna de humo"
                          " (%d px de luz cambiados)" % (nombre, max_fuera, tol, x, y, int(fuera.sum())))
    print()
    if medidas == 0:
        print("VEREDICTO DIA: SIN MEDIDA (no hay ninguna vista comparable)")
        return 3
    if fallos:
        print("VEREDICTO DIA: FALLA")
        for f in fallos:
            print("  [FALLA] " + f)
        return 1
    print("VEREDICTO DIA: PASA (la luz no se mueve mas de %.0f/255 en ningun pixel fuera de la columna"
          " de humo de un emisor; el humo es aleatorio por corrida y es R3)" % tol)
    return 0


if __name__ == "__main__":
    sys.exit(main())
