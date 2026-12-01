# [DELTA] LUMINA 2.0 (2026-11-21) - LA COSTURA POZO/COLA, EN NUMEROS.
#
# POR QUE EXISTE: el reporte del General -"iluminan poco, sin embargo tienen como un area alrededor que
# ilumina demasiado... un circulo y luego la luminancia extra"- es un PERFIL RADIAL alrededor de un
# emisor DEBIL, y `luz_perfil.py --centro pico` se centra en el PICO de la imagen (en la escena `halos`
# eso es la antorcha de ALMA, la mas brillante, no la de redstone). Aqui se centra en cada emisor por
# su cuenta y se calibra la escala CON LA PROPIA ESCENA: los dos emisores estan a `--sep` bloques, asi
# que la distancia en pixeles entre sus charcos da los pixeles por bloque SIN depender del FOV.
#
# USO:
#   python scripts/luz_halo.py build/shots/halo-viejo/screenshots/shot.png
#   python scripts/luz_halo.py <png> --ref <png>     (delta por radio: lo que importa del A/B)
#
# ASCII puro.

import argparse
import sys

try:
    from PIL import Image
except ImportError:
    sys.exit('falta Pillow: pip install pillow')

import numpy as np


def luma(png):
    a = np.asarray(Image.open(png).convert('RGB'), dtype=np.float32) / 255.0
    return a[:, :, 0] * 0.2126 + a[:, :, 1] * 0.7152 + a[:, :, 2] * 0.0722


def centro_pozo(x, x0, x1):
    """El centro del charco: el centroide del 1 % mas brillante de ESTA mitad de la imagen."""
    trozo = x[:, x0:x1]
    umbral = np.percentile(trozo, 99.0)
    m = trozo >= umbral
    if not m.any():
        return None
    ys, xs = np.nonzero(m)
    return (float(xs.mean()) + x0, float(ys.mean()))


def radial(x, centro, ppb, hasta, paso=0.5):
    h, w = x.shape
    yy, xx = np.mgrid[0:h, 0:w]
    r = np.sqrt((xx - centro[0]) ** 2 + (yy - centro[1]) ** 2) / ppb
    filas = []
    d = 0.0
    while d <= hasta:
        m = (r >= d - paso / 2.0) & (r < d + paso / 2.0)
        if m.sum() == 0:
            break
        filas.append((d, float(x[m].mean())))
        d += paso
    return filas


def ambos(png, sep, hasta):
    x = luma(png)
    w = x.shape[1]
    c_izq = centro_pozo(x, 0, w // 2)
    c_der = centro_pozo(x, w // 2, w)
    if c_izq is None or c_der is None:
        sys.exit('no encontre los dos charcos en ' + png)
    ppb = float(np.hypot(c_der[0] - c_izq[0], c_der[1] - c_izq[1])) / sep
    return x, c_izq, c_der, ppb


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('png')
    ap.add_argument('--ref', default=None, help='la otra captura del A/B (misma escena)')
    ap.add_argument('--sep', type=float, default=28.0,
                    help='bloques entre los dos emisores de la escena `halos` (default 28)')
    ap.add_argument('--hasta', type=float, default=20.0, help='radio maximo en bloques')
    ap.add_argument('--paso', type=float, default=0.5, help='paso del perfil, en bloques')
    args = ap.parse_args()

    x, ci, cd, ppb = ambos(args.png, args.sep, args.hasta)
    print('== ' + args.png)
    print('ppb=%.3f px/bloque (calibrado con los %g bloques entre los dos emisores)' % (ppb, args.sep))
    print('max=%.3f  p99=%.3f  media=%.3f' % (x.max(), np.percentile(x, 99), x.mean()))
    ri = radial(x, ci, ppb, args.hasta, args.paso)
    rd = radial(x, cd, ppb, args.hasta, args.paso)

    ref = None
    if args.ref:
        xr, _, _, ppbr = ambos(args.ref, args.sep, args.hasta)
        ref = True
        print('\n== ' + args.ref)
        print('ppb=%.3f  max=%.3f  media=%.3f' % (ppbr, xr.max(), xr.mean()))
        # el centro de la referencia se toma de SUS charcos
        _, cir, cdr, _ = ambos(args.ref, args.sep, args.hasta)
        rir = dict(radial(xr, cir, ppbr, args.hasta, args.paso))
        rdr = dict(radial(xr, cdr, ppbr, args.hasta, args.paso))

    print('\n        --- REDSTONE (nivel 7: pozo hasta 7, cola 8..14) ---    --- ALMA (nivel 10) ---')
    if ref:
        print('radio   nueva   ref    delta      nueva   ref    delta')
    else:
        print('radio   luma    luma')
    for (d, vi), (_, vd) in zip(ri, rd):
        if ref:
            print('%5.1f   %.3f  %.3f  %+.3f     %.3f  %.3f  %+.3f'
                  % (d, vi, rir.get(d, float('nan')), vi - rir.get(d, float('nan')),
                     vd, rdr.get(d, float('nan')), vd - rdr.get(d, float('nan'))))
        else:
            print('%5.1f   %.3f          %.3f' % (d, vi, vd))


if __name__ == '__main__':
    main()
