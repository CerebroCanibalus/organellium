# tinte_ab.py - EL A/B DEL TINTE DEL CRISTAL (G15), en un solo comando.
#
# QUE MIDE: dos capturas de LA MISMA escena (una con el tinte encendido y otra apagado) y devuelve,
# por imagen, la luma, el croma y la DOMINANCIA ROJA media. La dominancia es lo que distingue "mas
# oscuro" de "de otro color": `R - (G + B) / 2`, en 0..1. Un cristal rojo tiene que SUBIRLA; una
# version simplemente mas oscura la deja igual.
#
# POR QUE NO BASTA EL CROMA: el croma mide saturacion, y un ambar tambien es saturado. Lo que se
# pregunta aqui es si el canal rojo manda, que es exactamente lo que hace un filtro rojo.
#
# USO:
#   python scripts/tinte_ab.py <png-on> <png-bg-off> [--region x0,y0,x1,y1]
#
# ASCII puro. (o_-)
import sys

import numpy as np
from PIL import Image


def leer(ruta, region=None):
    a = np.asarray(Image.open(ruta).convert('RGB'), dtype=np.float32) / 255.0
    if region is not None:
        x0, y0, x1, y1 = region
        a = a[y0:y1, x0:x1]
    return a


def medidas(a):
    luma = 0.299 * a[:, :, 0] + 0.587 * a[:, :, 1] + 0.114 * a[:, :, 2]
    mx = a.max(axis=2)
    mn = a.min(axis=2)
    croma = np.where(mx > 1e-6, (mx - mn) / np.maximum(mx, 1e-6), 0.0)
    rojo = a[:, :, 0] - 0.5 * (a[:, :, 1] + a[:, :, 2])
    return float(luma.mean()), float(croma.mean()), float(rojo.mean())


def main():
    if len(sys.argv) < 3:
        print(__doc__ or 'uso: tinte_ab.py <on.png> <off.png> [--region x0,y0,x1,y1]')
        return 2
    region = None
    if '--region' in sys.argv:
        i = sys.argv.index('--region')
        region = tuple(int(v) for v in sys.argv[i + 1].split(','))
    on = leer(sys.argv[1], region)
    off = leer(sys.argv[2], region)
    if on.shape != off.shape:
        print('las dos imagenes no miden lo mismo: %s vs %s' % (on.shape, off.shape))
        return 1
    lon, con, ron = medidas(on)
    loff, coff, roff = medidas(off)
    print('region: %s' % ('completa' if region is None else str(region)))
    print('%-22s %8s %8s %10s' % ('imagen', 'luma', 'croma', 'rojo'))
    print('%-22s %8.5f %8.4f %10.5f' % ('tinte ON', lon, con, ron))
    print('%-22s %8.5f %8.4f %10.5f' % ('tinte OFF', loff, coff, roff))
    dl = (lon - loff) / max(loff, 1e-6) * 100.0
    print('vs OFF: luma %+.2f %%  croma %+.4f  rojo %+.5f' % (dl, con - coff, ron - roff))
    if ron > roff:
        print('VEREDICTO: el cristal TINE (el canal rojo manda mas con el tinte encendido)')
    else:
        print('VEREDICTO: el cristal NO tine (el rojo no sube): revisar la escena o el flag')
    return 0


if __name__ == '__main__':
    sys.exit(main())
