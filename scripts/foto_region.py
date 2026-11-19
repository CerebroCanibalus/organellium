"""Mide una zona de una foto, o compara dos zonas (o una con su espejo).

Uso:
  python scripts/foto_region.py dos    <a.png> <b.png> --zona x0 y0 x1 y1 [--etiquetas A B]
  python scripts/foto_region.py espejo <foto.png>     --zona x0 y0 x1 y1 [--eje x|y]

POR QUE EXISTE: las puertas de LUMINA que se juzgan con foto (G7b, G17, G18) piden un NUMERO, y el
ojo sobre un PNG de 2 MP no lo da. `--espejo` es la forma de comparar dos mitades de la MISMA escena
sin A/B: la escena `material` es simetrica a proposito, asi que su luz tambien tiene que serlo.

QUE PUBLICA: la mediana de R,G,B (no el promedio: un borde de 1 px no puede mover el resultado), la
luma Rec.709, y dE CIE76 entre las dos medianas, calculado en Lab desde sRGB (D65). dE < 1 es
"invisible"; la puerta de G7b pide 0,02 en las unidades 0..1 del proyecto, que es dE 2 en CIE.

ASCII puro. (o_-)
"""
import sys

import numpy as np
from PIL import Image


def _srgb_a_lineal(c):
    c = np.asarray(c, dtype=np.float64)
    return np.where(c <= 0.04045, c / 12.92, ((c + 0.055) / 1.055) ** 2.4)


def _lab(rgb):
    """sRGB (0..1) -> Lab D65, la conversion de manual. (o_-)"""
    lin = _srgb_a_lineal(rgb)
    m = np.array([[0.4124564, 0.3575761, 0.1804375],
                  [0.2126729, 0.7151522, 0.0721750],
                  [0.0193339, 0.1191920, 0.9503041]])
    xyz = m @ lin
    blanco = np.array([0.95047, 1.00000, 1.08883])
    t = xyz / blanco
    f = np.where(t > 0.008856, np.cbrt(t), (7.787 * t) + (16.0 / 116.0))
    return np.array([116.0 * f[1] - 16.0, 500.0 * (f[0] - f[1]), 200.0 * (f[1] - f[2])])


def _mediana(a, x0, y0, x1, y1):
    m = a[y0:y1, x0:x1].reshape(-1, 3)
    return np.median(m, axis=0)


def _luma(c):
    return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2]


def _imprime(nombre, c):
    print('%-10s R=%.4f G=%.4f B=%.4f luma=%.4f' % (nombre, c[0], c[1], c[2], _luma(c)))


def _carga(ruta):
    return np.asarray(Image.open(ruta).convert('RGB'), dtype=np.float64) / 255.0


def main():
    argv = sys.argv[1:]
    if len(argv) < 2:
        print(__doc__)
        return 2
    modo = argv[0]
    zona = None
    eje = 'x'
    etiquetas = ('A', 'B')
    i = 1
    while i < len(argv):
        if argv[i] == '--zona':
            zona = [int(v) for v in argv[i + 1:i + 5]]
            i += 5
        elif argv[i] == '--eje':
            eje = argv[i + 1]
            i += 2
        elif argv[i] == '--etiquetas':
            etiquetas = (argv[i + 1], argv[i + 2])
            i += 3
        else:
            i += 1
    if zona is None:
        print('falta --zona x0 y0 x1 y1')
        return 2
    x0, y0, x1, y1 = zona

    if modo == 'dos':
        a = _carga(argv[1])
        b = _carga(argv[2])
        ca = _mediana(a, x0, y0, x1, y1)
        cb = _mediana(b, x0, y0, x1, y1)
        _imprime(etiquetas[0], ca)
        _imprime(etiquetas[1], cb)
        d = np.abs(_lab(ca) - _lab(cb))
        print('dE76=%.4f  |dLuma|=%.4f  dLuma%%=%+.2f%%' % (
            float(np.linalg.norm(d)), abs(_luma(ca) - _luma(cb)),
            100.0 * (_luma(cb) - _luma(ca)) / _luma(ca) if _luma(ca) else 0.0))
        return 0

    if modo == 'espejo':
        a = _carga(argv[1])
        ca = _mediana(a, x0, y0, x1, y1)
        if eje == 'x':
            cb = _mediana(a, a.shape[1] - x1, y0, a.shape[1] - x0, y1)
        else:
            cb = _mediana(a, x0, a.shape[0] - y1, x1, a.shape[0] - y0)
        _imprime('original', ca)
        _imprime('espejo', cb)
        d = np.abs(_lab(ca) - _lab(cb))
        print('dE76=%.4f  |dLuma|=%.4f' % (float(np.linalg.norm(d)), abs(_luma(ca) - _luma(cb))))
        return 0

    print('modo desconocido: ' + modo)
    return 2


if __name__ == '__main__':
    sys.exit(main())
