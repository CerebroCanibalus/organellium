# [DELTA] LUMINA 2.0 (2026-11-18) - EL PERFIL RADIAL DE UNA CAPTURA, SIN INTERPRETACION.
#
# POR QUE EXISTE: el juicio de un cambio de luz se hacia con el OJO y con numeros copiados a mano en
# cada corrida (max, p95, el perfil por anillos). Con esto, una captura y una referencia se comparan en
# un comando y el numero sale igual siempre.
#
# USO:
#   python scripts/luz_perfil.py build/shots/p1-ley/screenshots/shot.png
#   python scripts/luz_perfil.py build/shots/p1-ley/screenshots/shot.png --ref build/shots/p1-base/screenshots/shot.png
#   python scripts/luz_perfil.py <png> --giro           # perfil por SECTOR (mide si el charco es circulo)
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


def radial(x, ppb, centro=None):
    h, w = x.shape
    if centro is None:
        cx, cy = w // 2, h // 2
    else:
        cx, cy = centro
    yy, xx = np.mgrid[0:h, 0:w]
    r = np.sqrt((xx - cx) ** 2 + (yy - cy) ** 2) / ppb
    filas = []
    for d in range(0, 16):
        m = (r >= d - 0.5) & (r < d + 0.5)
        if m.sum() == 0:
            break
        filas.append((d, float(x[m].mean()), int(m.sum())))
    return filas


def sectores(x, ppb, radio_bloques=5.0):
    """Luma media por SECTOR de 45 grados a `radio_bloques` del centro: un circulo da 8 iguales."""
    h, w = x.shape
    cx, cy = w // 2, h // 2
    yy, xx = np.mgrid[0:h, 0:w]
    dx = (xx - cx) / ppb
    dy = (yy - cy) / ppb
    r = np.sqrt(dx * dx + dy * dy)
    ang = (np.degrees(np.arctan2(dy, dx)) + 360.0) % 360.0
    m = r <= radio_bloques
    out = []
    for k in range(8):
        s = m & (ang >= k * 45.0) & (ang < (k + 1) * 45.0)
        out.append((k * 45, float(x[s].mean()) if s.sum() else 0.0))
    return out


def centro_del_pico(x, radio_px=12):
    """El centro REAL del charco: el maximo de la luma SUAVIZADA.

    POR QUE HACE FALTA: la camara del arnes esta a `pitch=89`, no a 90, asi que el centro de la
    PANTALLA no es el punto del suelo bajo la camara (con 26 bloques de altura, un grado son ~0,45
    bloques). Medir el radio desde el centro geometrico mete ese desplazamiento como si fuera falta de
    circularidad, y ademas castiga mas al charco MAS GRANDE (el error es un porcentaje mayor de su
    radio). Con el pico, la medida es del charco y no del encuadre.
    """
    h, w = x.shape
    k = radio_px
    # media movil por suma integral (barata y sin dependencias)
    ii = np.pad(x, ((1, 0), (1, 0))).cumsum(0).cumsum(1)
    suma = (ii[k:, k:] - ii[:-k, k:] - ii[k:, :-k] + ii[:-k, :-k])
    py, px = np.unravel_index(int(np.argmax(suma)), suma.shape)
    return px + k // 2, py + k // 2


def forma(x, ppb, umbral=0.14, direcciones=36, r_max=18.0, centro=None):
    """El ISO-CONTORNO del charco: en cada direccion, a que distancia cae por debajo del umbral.

    Es la medida que juzga la FORMA de verdad. Los sectores promedian AREAS (un triangulo de 45
    grados mete mas pixeles cerca del centro que lejos), asi que un charco perfectamente circular
    puede dar min/max < 1 por la geometria del muestreo. Aqui se mide el RADIO en cada direccion, que
    es lo que el ojo ve. Un circulo da 1,000; el diamante de vanilla, esquinas cortas.
    """
    h, w = x.shape
    if centro is None:
        cx, cy = w // 2, h // 2
    else:
        cx, cy = centro
    radios = []
    for k in range(direcciones):
        ang = 2.0 * np.pi * k / direcciones
        dx, dy = np.cos(ang), np.sin(ang)
        r = 0.0
        while r < r_max:
            px = int(round(cx + dx * r * ppb))
            py = int(round(cy + dy * r * ppb))
            if px < 0 or py < 0 or px >= w or py >= h:
                break
            if x[py, px] < umbral:
                break
            r += 0.05
        radios.append(r)
    return radios


def estructura(mask):
    """Erosiona 1 pixel (vecindad de 4) una mascara booleana.

    POR QUE: en una escena con lava o fuego las PARTICULAS (humo, chispas) cambian muchos pixeles
    AISLADOS entre dos corridas, y una diferencia de LUZ es una region CONEXA. Sin separar las dos
    cosas, un A/B de iluminacion sobre lava mide el humo: medido el 18-11, la diferencia entre dos
    brazos era 1.336 pixeles sueltos con valores 0,045 contra 0,292 (chispas), no luz.
    """
    m = mask.copy()
    m[1:, :] &= mask[:-1, :]
    m[:-1, :] &= mask[1:, :]
    m[:, 1:] &= mask[:, :-1]
    m[:, :-1] &= mask[:, 1:]
    return m


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('png')
    ap.add_argument('--ref', default=None, help='otra captura para comparar (vanilla o base)')
    ap.add_argument('--ppb', type=float, default=31.43, help='pixeles por bloque (calibrado del arnes)')
    ap.add_argument('--giro', action='store_true', help='perfil por SECTOR (circularidad)')
    ap.add_argument('--centro', choices=['pantalla', 'pico'], default='pantalla',
                    help='desde donde se miden los radios: el centro de la PANTALLA o el PICO del '
                         'charco (pitch=89 desplaza el centro ~0,45 bloques)')
    ap.add_argument('--forma', type=float, default=None,
                    help='mide el ISO-CONTORNO a este umbral de luma (p.ej. 0.14): el radio en 36 '
                         'direcciones y min/max. Es la medida buena de "el charco es un circulo"')
    args = ap.parse_args()

    a = luma(args.png)
    print('== ' + args.png)
    print('max=%.3f  p99=%.3f  p95=%.3f  media=%.3f  >0.90=%.2f%%  >0.99=%.2f%%'
          % (a.max(), np.percentile(a, 99), np.percentile(a, 95), a.mean(),
             100 * (a > 0.90).mean(), 100 * (a > 0.99).mean()))

    cen_a = centro_del_pico(a) if args.centro == 'pico' else None
    ra = radial(a, args.ppb, cen_a)
    ref = None
    if args.ref:
        ref = luma(args.ref)
        cen_r = centro_del_pico(ref) if args.centro == 'pico' else None
        rb = {d: v for (d, v, _n) in radial(ref, args.ppb, cen_r)}
        print('\n== ' + args.ref)
        print('max=%.3f  p99=%.3f  p95=%.3f' % (ref.max(), np.percentile(ref, 99), np.percentile(ref, 95)))

    print('\nradio   nueva' + ('    ref     delta' if ref is not None else ''))
    for d, v, n in ra:
        if ref is not None:
            rv = rb.get(d, float('nan'))
            print('%2d bl   %.3f   %.3f   %+.3f' % (d, v, rv, v - rv))
        else:
            print('%2d bl   %.3f   (%d px)' % (d, v, n))

    if args.giro:
        print('\nsector   ' + str(args.png).split('/')[-2])
        ss = sectores(a, args.ppb)
        vals = [v for _k, v in ss]
        for k, v in ss:
            print('%3d-%-3d  %.3f' % (k, k + 45, v))
        if max(vals) > 1e-6:
            print('circularidad = min/max = %.3f  (1,000 = circulo perfecto; el diamante de vanilla'
                  ' por filas da esquinas bajas)' % (min(vals) / max(vals)))

    if args.forma is not None:
        print('\nforma: umbral de luma = %.2f' % args.forma)
        for etiqueta, img in ([('nueva', a), ('ref', ref)] if ref is not None else [('nueva', a)]):
            rs = forma(img, args.ppb, args.forma, centro=cen_a if etiqueta == 'nueva' else cen_r)
            mn, mx, av = min(rs), max(rs), sum(rs) / len(rs)
            print('  %-6s radio: min=%.2f max=%.2f media=%.2f bloques  circularidad=%.3f'
                  % (etiqueta, mn, mx, av, (mn / mx) if mx > 0 else 0.0))
            print('         por direccion (0..350 cada 10 grados): '
                  + ' '.join('%.1f' % r for r in rs))

    if ref is not None:
        d = np.abs(a - ref)
        print('\ndiff: media=%.4f  p99=%.4f  pixeles>0.05=%.2f%%'
              % (d.mean(), np.percentile(d, 99), 100 * (d > 0.05).mean()))
        # [DELTA] LUMINA 2.0 (2026-11-18): LO CONEXO ES LUZ, LO SUELTO ES PARTICULA.
        for u in (0.02, 0.05):
            m = d > u
            e = estructura(m)
            print('  >%.2f: %6d px  |  tras erosionar (region CONEXA, o sea LUZ): %5d px (%.1f %%)'
                  % (u, int(m.sum()), int(e.sum()), 100.0 * e.sum() / max(1, m.sum())))


if __name__ == '__main__':
    main()
