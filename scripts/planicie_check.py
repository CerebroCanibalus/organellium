# -*- coding: utf-8 -*-
"""[DELTA] S5-V7 (2026-11-23) EL VERIFICADOR DE LA PLANICIE: 16 ANTORCHAS AISLADAS.

POR QUE EXISTE: el reporte del General es "luces sin color ni sombras y parches de luz random sin
fuente". Eso no se juzga con una foto de una escena cualquiera: hace falta un patron CONOCIDO donde
"bien" y "mal" se distingan por numeros.

LA ESCENA (`planicie` de `luz_captura.ps1`): plataforma sellada de 11 capas y 16 antorchas en rejilla
de 32 bloques, camara a plomo 100 bloques encima. Una antorcha alcanza 14, asi que cada pozo es un
DISCO de 14 bloques y el centro de cada celda esta a 16 de las cuatro antorchas: FUERA del alcance
de todas. O sea: lo que se encienda entre los discos ha atravesado piedra.

LA GEOMETRIA SE CONOCE, NO SE BUSCA: la camara esta en (0.5, 300, 0.5) mirando a plomo sobre el
suelo (y=200) con FOV vertical 70. La escala es `pxPorBloque = alto / (2 * 100 * tan(35))` y las 16
antorchas caen en `(+-48, +-16)`. El SIGNO del eje Z no importa: el conjunto de antorchas es simetrico.

ASCII puro. (o_-)
"""

import sys

import numpy as np
from PIL import Image

FOV_Y = 70.0          # el `-Fov 0.5` de `luz_captura.ps1` (0.5 = 70 grados)
ALTURA_CAM = 300.0    # `tp @s 0.5 300 0.5`
SUELO = 200.0         # la superficie de la plataforma
TORCH_XZ = (-48, -16, 16, 48)
SEPARACION = 32


def luma(rgb):
    return 0.2126 * rgb[:, :, 0] + 0.7152 * rgb[:, :, 1] + 0.0722 * rgb[:, :, 2]


def mediana(img, cx, cy, r):
    """La mediana de un cuadro de lado 2r+1, en 0..255 por canal."""
    h, w = img.shape[:2]
    x0, x1 = max(0, int(cx) - r), min(w, int(cx) + r + 1)
    y0, y1 = max(0, int(cy) - r), min(h, int(cy) + r + 1)
    if x0 >= x1 or y0 >= y1:
        return None
    trozo = img[y0:y1, x0:x1].reshape(-1, 3)
    return np.median(trozo, axis=0)


def main():
    if len(sys.argv) < 2:
        print("uso: planicie_check.py <foto.png>")
        return 2
    img = np.asarray(Image.open(sys.argv[1]).convert("RGB"), dtype=np.float64)
    h, w = img.shape[:2]

    # [DELTA] S5-V7b (2026-11-23) **LA ESCALA SE MIDE EN LA FOTO, NO SE CREE EL FOV.**
    #
    # MEDIDO: `-Fov 0.5` escribe `fov:0.5` en `options.txt` (un campo en GRADOS) y el juego no lo
    # lee como 70 => con la formula del FOV la plataforma salia a 4,59 px/bloque y no a 7,71: los
    # puntos de muestreo caian 150 px fuera y el veredicto era ruido. La plataforma mide 129 bloques
    # (-64..64) y es lo unico con brillo propio del fondo: su caja en la foto da la escala Y el
    # centro, sin depender de la camara, del FOV ni del `tp`. (x_x)
    L0 = luma(img)
    claro = L0 > 20.0                      # la plataforma; el cielo de medianoche es ~12
    por_col = claro.sum(axis=0)
    por_fila = claro.sum(axis=1)
    umbral_col = 0.25 * por_col.max()
    umbral_fila = 0.25 * por_fila.max()
    cols = np.where(por_col > umbral_col)[0]
    filas = np.where(por_fila > umbral_fila)[0]
    if len(cols) < 10 or len(filas) < 10:
        print("VEREDICTO PLANICIE: FALLA")
        print("  [FALLA] no encuentro la plataforma en la foto (la escena no se construyo?)")
        return 1
    x0, x1 = int(cols[0]), int(cols[-1])
    y0, y1 = int(filas[0]), int(filas[-1])
    LADOS = 129                            # -64..64 inclusive
    px_bloque = ((x1 - x0 + 1) + (y1 - y0 + 1)) / (2.0 * LADOS)
    cx0, cy0 = (x0 + x1) / 2.0, (y0 + y1) / 2.0

    def pixel(wx, wz):
        return cx0 + wx * px_bloque, cy0 - wz * px_bloque

    # (1) LAS 16 ANTORCHAS: su pozo tiene que estar encendido y CALIDO.
    antorchas = []
    for tx in TORCH_XZ:
        for tz in TORCH_XZ:
            px, py = pixel(tx, tz)
            m = mediana(img, px, py, 10)
            if m is not None:
                antorchas.append((tx, tz, m))
    lums = [0.2126 * m[0] + 0.7152 * m[1] + 0.0722 * m[2] for _, _, m in antorchas]
    calidos = [m[0] - m[2] for _, _, m in antorchas]
    min_lum = min(lums) if lums else 0.0
    min_cal = min(calidos) if calidos else -255.0
    media_lum = float(np.mean(lums)) if lums else 0.0

    # (2) LOS 9 CENTROS DE CELDA: a 16 de las cuatro antorchas => oscuros.
    centros = []
    for tx in (-48, -16, 16):
        for tz in (-48, -16, 16):
            px, py = pixel(tx + SEPARACION / 2, tz + SEPARACION / 2)
            m = mediana(img, px, py, 12)
            if m is not None:
                centros.append(0.2126 * m[0] + 0.7152 * m[1] + 0.0722 * m[2])
    max_centro = max(centros) if centros else 0.0
    media_centro = float(np.mean(centros)) if centros else 0.0

    # (3) LOS PARCHES: un pixel encendido LEJOS de toda antorcha es una fuga (la lava de una cueva
    # que atraviesa la plataforma, o el far tier pintando donde no hay nadie).
    L = luma(img)
    ys, xs = np.mgrid[0:h, 0:w]
    wx = (xs - cx0) / px_bloque + 0.5
    wz = -(ys - cy0) / px_bloque + 0.5
    d = np.full((h, w), 1e9)
    for tx in TORCH_XZ:
        for tz in TORCH_XZ:
            d = np.minimum(d, np.maximum(np.abs(wx - tx), np.abs(wz - tz)))
    encendido = L > 90.0
    total_enc = int(encendido.sum())
    lejos_enc = int((encendido & (d > 15.0)).sum())
    frac_lejos = (lejos_enc / total_enc) if total_enc else 0.0
    frac_enc = total_enc / float(h * w)

    print("foto: %s  %dx%d   escala=%.3f px/bloque" % (sys.argv[1], w, h, px_bloque))
    print("  antorchas: n=%d  luma min=%.1f media=%.1f  calidez min(R-B)=%.1f"
          % (len(antorchas), min_lum, media_lum, min_cal))
    print("  centros de celda: n=%d  luma max=%.1f media=%.1f"
          % (len(centros), max_centro, media_centro))
    print("  pixeles encendidos (luma>90): %.1f %%   de ellos LEJOS (>15 bloques de toda antorcha): %.2f %%"
          % (100.0 * frac_enc, 100.0 * frac_lejos))

    fallos = []
    if len(antorchas) != 16:
        fallos.append("no se pudieron muestrear las 16 antorchas (%d)" % len(antorchas))
    if min_lum < 75.0:
        fallos.append("hay antorchas SIN pozo: luma min=%.1f (pide >=75)" % min_lum)
    if min_cal < 20.0:
        fallos.append("hay antorchas SIN color calido: R-B min=%.1f (pide >=20)" % min_cal)
    if max_centro > 55.0:
        fallos.append("hay luz ENTRE las antorchas: luma max=%.1f en el centro de una celda (pide <=55)"
                      % max_centro)
    if frac_lejos > 0.02:
        fallos.append("hay PARCHES sin fuente: %.2f %% de los pixeles encendidos estan a mas de 15 "
                      "bloques de toda antorcha (pide <=2 %%)" % (100.0 * frac_lejos))
    if frac_enc > 0.45:
        fallos.append("la imagen esta inundada de luz: %.1f %% encendida (16 discos de radio 14 son "
                      "~28 %%; pide <=45 %%)" % (100.0 * frac_enc))

    if fallos:
        print("VEREDICTO PLANICIE: FALLA")
        for f in fallos:
            print("  [FALLA] " + f)
        return 1
    print("VEREDICTO PLANICIE: PASA")
    print("  [ OK ] las 16 antorchas con pozo (luma min=%.1f) y calidas (R-B min=%.1f)" % (min_lum, min_cal))
    print("  [ OK ] nada entre los pozos (luma max en celda=%.1f)" % max_centro)
    print("  [ OK ] sin parches sin fuente (%.2f %% lejos)" % (100.0 * frac_lejos))
    return 0


if __name__ == "__main__":
    sys.exit(main())
