# [DELTA] LUMINA 2.0 P6-quater (2026-11-18): LEE EL INSTRUMENTO `w = 5`.
#
# `-Escena sala-ab -ExtraCfg "organellium.light.field.terminos=true"` pinta, por vertice, los TRES
# terminos de la composicion CRUDOS (sin textura ni tinte):
#
#   R = autoridad   (0 = manda vanilla; 1 = manda el volumen)
#   G = cola * 4    (el resplandor de la rejilla lejana)
#   B = propio      (el brillo que aporta el volumen)
#
# Con eso se distingue en UNA imagen lo que una captura normal confunde: si al encender la GI la
# AUTORIDAD cambia (R), el problema es quien manda; si solo cambia `propio` (B), el problema es la
# magnitud y el color viene de otra parte.
#
# ASCII puro.
import sys
import numpy as np
from PIL import Image


def canales(path):
    a = np.asarray(Image.open(path).convert('RGB'), dtype=np.float32)
    return a[:, :, 0] / 255.0, a[:, :, 1] / 255.0, a[:, :, 2] / 255.0


def main(base):
    shots = ('ab1-gi-off', 'ab2-gi1b', 'ab3-gi4b', 'ab4-control')
    R, G, B = {}, {}, {}
    for t in shots:
        R[t], G[t], B[t] = canales(base + '/' + t + '.png')
    print('%-12s %-10s %-10s %-10s' % ('foto', 'autoridad', 'cola*4', 'propio'))
    for t in shots:
        print('%-12s %-10.4f %-10.4f %-10.4f' % (t, R[t].mean(), G[t].mean(), B[t].mean()))
    print()
    d_aut = np.abs(R['ab3-gi4b'] - R['ab1-gi-off'])
    print('AUTORIDAD: cambia en %.2f %% de los pixeles (|dif| > 0.02), dif media %.4f'
          % (100.0 * (d_aut > 0.02).mean(), d_aut.mean()))
    d_pro = B['ab3-gi4b'] - B['ab1-gi-off']
    print('PROPIO   : sube en %.2f %% de los pixeles, dif media %+.4f, p99 %+.4f'
          % (100.0 * (d_pro > 0.02).mean(), d_pro.mean(), np.percentile(d_pro, 99)))
    if (d_aut > 0.02).any():
        ys, xs = np.nonzero(d_aut > 0.02)
        print('  la autoridad cambia en: x %d..%d y %d..%d' % (xs.min(), xs.max(), ys.min(), ys.max()))
    # donde la autoridad NO cambio, ver si el brillo del volumen subio
    quieto = d_aut <= 0.02
    if quieto.any():
        print('  en los pixeles donde la autoridad NO cambio: propio %+.4f de media'
              % float(d_pro[quieto].mean()))
    print()
    print('CONTROL: autoridad ab4 vs ab1: dif media %.4f ; propio %+.4f'
          % (np.abs(R['ab4-control'] - R['ab1-gi-off']).mean(),
             float((B['ab4-control'] - B['ab1-gi-off']).mean())))


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '.')
