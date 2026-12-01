"""Veredicto de COLOR de una foto de LUMINA: dice si una zona esta calida, fria o gris.

Uso:
  python scripts/foto_veredicto.py <foto.png> --zona x0 y0 x1 y1 [--zona ...] [--etiqueta NOMBRE]

POR QUE EXISTE: el defecto del 23-11 ("la luz es pura vanilla, sin color") tiene una huella digital
EXACTA y medible: si el campo llega a cero, `orgTonoDe` devuelve BLANCO y el pixel sale con R=G=B
exacto. Un ojo sobre un PNG de 2 MP dice "se ve raro"; esto dice "0 pixeles con croma en 400x400".
Y al contrario: un charco de antorcha tiene que salir CALIDO (R > B) con croma alto.

QUE PUBLICA por zona (mediana, no promedio: un borde de 1 px no puede mover el numero):
  - R, G, B y la luma Rec.709 (0..255).
  - CROMA = (max - min) / max  (0 = gris exacto, 1 = un canal solo).
  - R-B (la calidez en unidades de 0..255).
  - los pixeles con croma <= 1/255 (los "grises exactos") sobre el total de la zona.
  - VEREDICTO: CALIDO (R-B >= 6 y croma >= 0.08), FRIO (B-R >= 6), GRIS (croma <= 0.02), TINTE (resto).

ASCII puro. (o_-)
"""
import sys

import numpy as np
from PIL import Image


def _zonas(argv):
    """Lee --zona x0 y0 x1 y1 (varias) y --etiqueta (una por zona, opcional). (o_-)"""
    zonas = []
    etiquetas = []
    i = 0
    while i < len(argv):
        if argv[i] == '--zona':
            zonas.append(tuple(int(v) for v in argv[i + 1:i + 5]))
            i += 5
        elif argv[i] == '--etiqueta':
            etiquetas.append(argv[i + 1])
            i += 2
        else:
            i += 1
    while len(etiquetas) < len(zonas):
        etiquetas.append('zona%d' % (len(etiquetas) + 1))
    return zonas, etiquetas


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    ruta = sys.argv[1]
    zonas, etiquetas = _zonas(sys.argv[2:])
    if not zonas:
        print('falta --zona x0 y0 x1 y1')
        return 2

    img = np.asarray(Image.open(ruta).convert('RGB'), dtype=np.float64)
    alto, ancho = img.shape[:2]
    print('foto: %s  %dx%d' % (ruta, ancho, alto))

    for (x0, y0, x1, y1), et in zip(zonas, etiquetas):
        x0 = max(0, min(x0, ancho - 1))
        x1 = max(x0 + 1, min(x1, ancho))
        y0 = max(0, min(y0, alto - 1))
        y1 = max(y0 + 1, min(y1, alto))
        bloque = img[y0:y1, x0:x1].reshape(-1, 3)
        med = np.median(bloque, axis=0)
        r, g, b = med
        mx = max(r, g, b)
        mn = min(r, g, b)
        croma = 0.0 if mx <= 0 else (mx - mn) / mx
        luma = 0.2126 * r + 0.7152 * g + 0.0722 * b
        # "gris exacto": los tres canales a menos de 1 nivel de 255 entre si
        grises = int(np.count_nonzero((bloque.max(axis=1) - bloque.min(axis=1)) <= 1))
        total = bloque.shape[0]
        calidez = r - b

        if croma <= 0.02:
            ver = 'GRIS'
        elif calidez >= 6.0 and croma >= 0.08:
            ver = 'CALIDO'
        elif -calidez >= 6.0 and croma >= 0.08:
            ver = 'FRIO'
        else:
            ver = 'TINTE'

        print('  %-10s (%d,%d)-(%d,%d)  rgb=(%3.0f,%3.0f,%3.0f)  luma=%5.1f  croma=%.3f  R-B=%+5.1f'
              '  grises=%d/%d  => %s'
              % (et, x0, y0, x1, y1, r, g, b, luma, croma, calidez, grises, total, ver))
    return 0


if __name__ == '__main__':
    sys.exit(main())
